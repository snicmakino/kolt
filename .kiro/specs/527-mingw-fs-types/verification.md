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

- mingwMain actuals の実行時検証は #531 の Windows CI が所有（design Revalidation Triggers）。特に: FileWatcher（RDCW の overflow 時 rescan 合図、watch 解放経路、root subtree watch と autoAddNewDirs の二重配送 — レビュー FYI 3 件）、Flock の errno マッピング、Symlink の CreateSymbolicLinkW→CopyFileW フォールバック
- `.def` の mingw_x64 branch 本対応は #529（ハーネスの def-mingw.patch が出発点）
