# LocLab — 给 AI 编程助手的说明

LocLab 是 Android 虚拟定位 App（Kotlin，XML + ViewBinding，minSdk 24）。这份文件给 Claude Code、Codex、Cursor 等助手看：用户多半是带着一个 bug 来的，请查清原因、改好、验证。

## 命令

```bash
./gradlew :app:testDebugUnitTest                       # 全部单元测试
./gradlew :app:testDebugUnitTest --tests '*GeoMath*'   # 只跑一部分
./gradlew :app:assembleDebug                           # 编译，产物在 app/build/outputs/apk/debug/
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -s 'LocLab/*' AndroidRuntime:E
```

要 JDK 17 和 Android SDK 35。本机没有环境时，把分支推到复刻仓库，GitHub Actions 的 Build 会跑测试并产出安装包。

自己编译的安装包签名和正式版不同，手机上要先卸载正式版，**已保存的内容会清空**。安装前先告诉用户，让他用云同步备份。

## 先问用户要什么

- 问题报告：App 里 设置 → 复制问题报告（版本、系统、运行状态、最近闪退、日志）。日志默认关，要先打开诊断日志再复现。
- 运行模式：免 ROOT、ROOT，还是纯 LSPosed。三种走的代码完全不同。
- 是所有 App 都不对，还是某一个。

## 从现象找代码

都在 `app/src/main/java/com/loclab/freelocation/` 下。

| 现象 | 先看 |
|---|---|
| 免 ROOT 定位不生效、跳回真实位置 | `engine/NoRootMockEngine.kt` |
| ROOT 模式定位不生效 | `engine/RootMockEngine.kt`、`engine/RootShell.kt` |
| 某个 App 里没变化、闪退或被识别 | `xposed/`：入口 `LocLabXposedModule.kt`，注入哪些 App 看 `InjectionPolicy.kt` |
| 国内地图 SDK 的定位 | `xposed/ChinaMapSdkHooks.kt` |
| 通知、后台被杀、路线中断 | `engine/MockLocationService.kt`、`engine/MockEngineController.kt` |
| 路线偏移、海拔、速度 | `util/OsrmRouteHelper.kt`、`util/ElevationHelper.kt`、`util/HumanMotionModel.kt` |
| 坐标偏几百米 | `util/CoordTransform.kt`（内部一律 WGS-84，只在显示和对接国内地图时换算） |
| 校园跑、步数、加速度 | `run/`、`sensor/`、`xposed/RunSensorHooks.kt` |
| 地图空白、图层 | `util/MapTileSources.kt`、`util/TileHttp.kt` |
| 首页、面板 | `ui/home/` |
| 云同步、备份 | `sync/` |
| 数据库、升级后丢数据 | `data/store/` |
| AI 助手 | `ai/`，见下一节 |

## AI 助手的结构

- `AiChatSession.kt`：对话、权限确认、撤销、存盘。Koog 的 Agent 跑循环，每次执行工具前都过 `runTool` 的权限判定。
- `KoogBridge.kt`：和 Koog 之间的转换，只在这里碰 Koog 的消息类型。
- `AiClient.kt`：OpenAI 兼容接口，各家服务商的特殊处理都在这里。
- `AgentPermission.kt`：聊天 / Agent 模式、四档权限、每个工具有没有风险。没登记的工具按有风险处理。
- `AiTools.kt`、`AiAppTools.kt`：App 自己的工具。加工具要同时写 schema、执行、`describe` 的说明和撤销办法，并在 `AgentPermission` 里登记。
- `McpTools.kt`：外部工具（MCP）。
- `util/AppCrashLog.kt`：用 ROOT 读目标 App 的闪退记录。只取闪退相关的行，去掉隐私后才给模型。
- `SourceCode.kt`：Agent 查 bug 时下载并阅读本仓库源码，不用令牌。

## 规矩

- 只改和问题有关的地方。能写单元测试就先写一个会失败的，再修。
- `xposed/` 跑在别人的进程里：不能抛异常出去，不能依赖 LocLab 自己的类以外的东西，每个 Hook 单独兜住。改动必须在装了 LSPosed 的真机上试，单元测试过了不算验证。
- 改数据库要加迁移（`data/store/`），并让 `DatabaseMigrationTest` 覆盖到。
- 界面文字三份都要改：`values/`（英文）、`values-zh/`、`values-ar/`。
- 密钥只用 `KeyStoreCipher` 加密后存在私有文件，不能放进 `loclab_prefs`（Xposed 能读到），不能写日志。
- 不要去掉 `app/build.gradle.kts` 里对 `slf4j-simple` 和 Jackson 的排除，原因写在旁边。
- Koog、MCP SDK、ktor、OkHttp 的版本是配套的，要升就一起升。
- 没有实际跑过的，不要说「已验证」，写明哪些没测。

## 交付

在复刻仓库新建分支 `fix/<简短英文>`，提交说明写清原因和怎么验证的。用户愿意的话，再向 `niuyajie520/LocLab-Android` 的 `main` 提合并请求。
