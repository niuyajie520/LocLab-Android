# v2 重构基线（Phase 0）

分支 `feat/v2-unified`，从 `main` 的 `5282611`（1.6.0 + GPS 补报 + GitHub 更新）拉出。

| 项目 | 基线值 |
|---|---|
| 命令 | `./gradlew clean testDebugUnitTest assembleRelease --no-daemon` |
| 结果 | BUILD SUCCESSFUL，81 个任务 |
| 耗时 | 56 s（冷 daemon，本机） |
| 单元测试 | 20 个测试类，87 个用例，0 失败 |
| R8 Release APK | 3,296,233 字节（3.14 MB） |
| Kotlin 警告 | 1 条（debug/release 各报一次）：`TileHttp.kt` 调用了已弃用的 osmdroid `computeExpirationTime(String, String, Long)` |
| 大文件 | `LocLabXposedModule.kt` 1,236 行；`OsmHelper.kt` 1,069 行；`LocLabDatabase.kt` 590 行 |

Phase 1 的门禁之一是消掉这条警告，做到 0 警告。
