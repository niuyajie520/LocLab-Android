# LocLab (位置工坊) 2.0.0-beta.3 — Clean Native Kotlin Rewrite

## 下载 / Download
到 [Releases](https://github.com/niuyajie520/LocLab-Android/releases/latest) 下载最新稳定版 APK。

> **2.0.0 是 beta 版**，在 [Releases](https://github.com/niuyajie520/LocLab-Android/releases) 页标为「预发布」，不推荐日常使用；App 内的自动更新只会提示稳定版。可以直接覆盖安装在 1.6.0 上，数据会自动迁移。

> 从 1.5.5 起换了新的签名证书。手机上装过旧版（1.5.4 及以前）的，需要先卸载旧版再安装。

Clean, maintainable Android (Kotlin + Gradle) rewrite of **LocLab (`com.loclab.freelocation`)** preserving all core features, faithful teal & Pixel Material 3 UI, **NOROOT + full Magisk ROOT + LSPosed/Vector Xposed module** architecture, and keyless **AMap / Google Maps / OpenStreetMap (`osmdroid`)** maps — with **zero** ads, payment/Stripe SDKs, login/paywalls, or obfuscated baggage.

## Key Metrics
- **Package**: `com.loclab.freelocation`
- **Version**: `2.0.0-beta.3` (`versionCode 20003`)
- **SDK**: `minSdk 24` / `compileSdk 35` / `targetSdk 35`
- **APK Size**: ~3 MB (R8 shrunk)
- **Signing**: release key is kept outside the repo (see *Build*)

## 2.0.0-beta.3 更新亮点
- **校园跑实时重力姿态对齐（`PoseGravityAligner`）**：基于物理重力 / 旋转四元数实时跟踪手机真实朝向，让模拟步态加速度在任意握持角度下沿真实重力轴投射，无新鲜姿态时自动回退静态 `DeviceCarryPose`。
- **ART 安全反检测（`AntiDetectionHooks`）**：在 App 与 `system_server` 侧同时拦截 `AppOpsManager` / `AppOpsService`（`OP_MOCK_LOCATION`）和 `Settings.Secure`（`mock_location` / `allow_mock_location`），不 Hook `ClassLoader` 或 `Throwable.getStackTrace`，适配 Android 14–16。
- **完整 NMEA-0183 实时改写（`NmeaSpoofer`）**：取代原仅屏蔽监听的做法，通过代理重写 `$GPGGA` / `$GPRMC` / `$GPGLL` / `$GPGSA` 并计算合法 XOR 校验和，同步处理 `removeNmeaListener` 防泄漏。
- **国内地图 SDK 级直接 Hook（`ChinaMapSdkHooks`）**：覆盖高德（`AMapLocation` → GCJ-02）、百度（`BDLocation` → BD-09/GCJ-02/WGS-84 自适应）与腾讯（`TencentLocationImpl` → GCJ-02），直接复用 `CoordTransform`。
- **多厂商 ROM 适配与系统豁免表（`VendorRegistry` / `SystemServiceHooks`）**：内置 HyperOS / MIUI、ColorOS（含 ColorOS 16 `OplusLocationProviderManager`）、OneUI、AOSP 类候选解析与系统定位/省电服务豁免。
- **合法 OUI MAC 与标准 BLE 广播工具（`RadioSpoofHelpers`）**：Wi‑Fi 回退 BSSID 使用常见消费级 OUI 确定性生成，BLE 扫描回放包严格符合 ≤31 字节标准 AD 结构。

## 校园跑专属模式（2.0.0 beta 新增）
- 「路线」页或「工具」页进入：选已保存路线、在地图上放一个标准 400 米跑道，或实地走一圈录下来（断电有草稿恢复）
- 配速 / m/s 双向换算 + 步行、慢跑、校园标准、体测四档预设；按里程（2/3/5 km）或圈数，到达后缓行或直接停
- 自动识别闭环 / 往返；每圈 ±1.5–1.8 m 左右漂移；暂停后可用摇杆走开，继续时先走回暂停点
- 里程、计步器、加速度计、气压计共用一个运动模型（按开始时间做种子，各进程算出的值一致）；可录 20 秒个人步态模板
- 计步器 / 加速度计 / 气压计联动需要 ROOT + LSPosed，且跑步 App 在模块作用域内

## 2.0.0 beta 更新亮点
- **底部 4 个标签**：定位 / 路线 / 环境与工具 / 我的，取代左侧抽屉；定位卡片顶部直接显示目标点地图，点一下进入选点。
- **环境快照**：在真实地点一键记录周围的 Wi‑Fi、基站和蓝牙，之后连同位置一起回放（ROOT / LSPosed，模拟位置在记录点 3 km 内才回放）。备份文件格式升级到 v2，旧备份照常导入。
- **气压计与蓝牙**（ROOT / LSPosed，设置里单独开关）：气压按模拟海拔的标准大气换算并带缓慢起伏；模拟期间屏蔽真实蓝牙信标，套用快照时回放快照里的蓝牙设备。
- **录制真实轨迹**：路线页 + → 录制，按距离抽稀、过滤漂移点，存为普通路线；路线可导出标准 GPX 1.1 文件。
- **阿拉伯语**与从右到左布局；坐标、编号在 RTL 下不再被打乱。
- **Android 7.x 兼容修复**：去掉几处只在 Android 8/9 才有的 API 调用。

## 1.5.7 更新亮点
- **AI 定位/路线实时热切换**：服务运行中由 AI 或界面更新坐标/路线时不再需要手动「停止模拟 → 开始模拟」，立即热更新并同步桥接配置，杜绝重复循环。
- **全局系统框架 (`android`) 作用域支持**：LSPosed / Vector 勾选「系统框架 (`android`)」即可安全作用于所有定位 App（钉钉、企业微信、微信、飞书、美团、各类地图等）；推荐作用域同步扩充。
- **高德地图 / 钉钉反检测增强**：屏蔽真实周边 Wi-Fi 扫描与 BSSID 泄露、屏蔽硬件 NMEA 交叉校验、补全 Android 12+ `android.location.LocationResult` 与 `isProviderEnabled` Hook。

## 1.5.6 更新亮点
- **Pixel 风格皮肤（Material 3 / Material You）**：设置内支持切换「经典青绿 / Pixel 蓝 / Pixel 动态取色」，完整适配浅色与深色模式；修复浅色模式顶栏菜单图标着色与设置页左侧空白对齐。
- **免 Key 国内高精度定位与自动地图切换**：新增国内两步区域偏置 `tbm=map` 地理编码与天安门中轴线自校准，严格执行 GCJ-02 → WGS-84 纠偏并防重复转换；「智能默认」按目标坐标自动切高德矢量（中国大陆）与谷歌矢量（海外）。
- **AI 助手升级**：支持多引擎真实路网规划（高德 / FOSSGIS OSRM / Valhalla）、拟人运动模型（加减速、过弯减速、微停顿）与服务商原生联网搜索自动接入（DeepSeek 官方原生搜索 `deepseek_web_search` + `/v1/tools/search`、通义千问 / 智谱 GLM / Kimi / OpenRouter，不支持或返回 400 自动回退内置免 Key 搜索）。
- **AI 路线生效与 LSPosed 稳定性修复**：完整复制 `-wal`/`-shm` 作用域库、空作用域自动兜底与状态回传，确保 AI 启动的位置/路线真正生效。

## AI 助手 (1.5.5 新增)
- 应用内 AI 对话：多会话新建/删除，支持 OpenAI 兼容接口（内置 OpenCode Go、DeepSeek 等常用服务商），自动联网拉取模型列表，可切换模型和思考等级。
- API key 只保存在应用私有存储里，用 AndroidKeyStore (AES-GCM) 加密，不会写进 Xposed 可读的配置。
- AI 可以直接调用 App 功能：搜索地点、设置模拟位置，按步行/骑行/驾车走真实路网规划路线。路线卡片出现在 AI 回复下方，点「确认启动」才会开始模拟，点「不满意」可以让 AI 重新规划。

- 两个模式：**聊天**能操作 LocLab 的全部功能；**Agent** 再加上外部工具（MCP）和查源码修 bug。
- 四档权限：只看不动、每次都问、自动（有风险才问）、完全权限；大部分操作可以撤销。

## 遇到 bug？让你自己的 AI 修
看 [docs/fix-with-ai.md](docs/fix-with-ai.md)。AI 编程助手请先读 [AGENTS.md](AGENTS.md)。

## Architecture
```text
app/src/main/java/com/loclab/freelocation/
├── LocLabApp.kt                        # App init, locale, active environment restore
├── ai/                                 # AI chat session (Koog agent), OpenAI-compatible client, tools, MCP, route planning
├── data/
│   ├── model/                          # Domain models (locations, routes, Wi-Fi, apps, environment snapshots)
│   ├── parser/CoordinateParser.kt      # WGS84 lat,lng, S-Code, geo:/Google Maps URLs, GPX
│   └── store/                          # Prefs, SQLite (LocLabSchema migrations), repository, backup/snapshot codecs
├── env/                                # Environment capture (Wi-Fi/cell/BLE scan), active snapshot, real fix
├── engine/
│   ├── NoRootMockEngine.kt             # LocationManager test providers
│   ├── RootMockEngine.kt               # ROOT engine + RootHookBridge (XSharedPreferences + JSON bridge)
│   ├── MockEngineController.kt         # StateFlow orchestrator
│   ├── MockLocationService.kt          # Foreground mock service (single + route)
│   ├── RouteRecordingService.kt        # Foreground real-track recorder
│   ├── RootShell.kt / LsposedScope.kt  # su runner, LSPosed/Vector scope management
│   └── JoystickOverlayService.kt …     # Joystick, quick tile, boot restore, external ADB API
├── xposed/                             # LSPosed/Vector module: location, GNSS + sensors, Wi-Fi, cell/SIM,
│                                       # Bluetooth, system_server hooks; config reader; object builders
├── util/                               # Geo math, map tiles, geocoder, barometer, GPX, route thinning, …
└── ui/
    ├── MainActivity.kt                 # Bottom 4-tab navigation + extended header + FAB
    ├── home/                           # Location tab: map preview, target card, history
    ├── route/                          # Route tab: stepper, recording, GPX export
    ├── nav/                            # Tools and Me tabs
    ├── env/ wifi/ targeted/ view/      # Tool pages
    ├── ai/ map/ dialogs/ settings/     # AI chat, map picker, dialogs, settings, setup guide, updates
    └── SkinManager.kt                  # Classic teal / Pixel skins

xposed-stub/                            # compileOnly Xposed API stubs (not bundled in APK)
```

## Build (macOS / Linux / Windows)
Requirements: JDK 17 + Android SDK (`platforms/android-35`).

- **macOS / Linux**:
  ```bash
  ./gradlew testDebugUnitTest assembleRelease
  ```
- **Windows**:
  ```bat
  gradlew.bat testDebugUnitTest assembleRelease
  ```
Output APK: `app/build/outputs/apk/release/app-release.apk`

Signing: put a properties file at `~/.loclab/signing.properties` (or point `LOCLAB_SIGNING_PROPS` at one):
```properties
storeFile=/absolute/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```
Without it, builds fall back to the standard Android debug key.

## LSPosed / Vector Setup (Optional Stealth & Per-App Hooks)
1. Install `LocLab-1.5.5.apk` on a Magisk / KernelSU rooted phone.
2. Open **LSPosed / Vector Manager** → enable **LocLab (位置工坊)** and select the target apps you want to spoof in its Scope (LocLab is automatically scoped to itself for self-check).
3. Force-stop and reopen **LocLab** → **Root Diagnostics** should show:
   - `Root granted (uid=0): true`
   - `Xposed Hook Active (self-check): true`
4. Switch **Run Mode** to **ROOT** in the overflow menu (`⋮` → `Run Mode`).

## External ADB API (when enabled in Settings)
```bash
adb shell am broadcast -a com.loclab.freelocation.ACTION_MOCK_START --ed lat 31.2304 --ed lng 121.4737
adb shell am broadcast -a com.loclab.freelocation.ACTION_MOCK_STOP
```

## License
LocLab is released under the [GNU General Public License v3.0 or later](LICENSE).
The campus-run motion model, gait template and step-event code are adapted from LocationSpoofer 3.0.1 (GPL-3.0); see [NOTICE](NOTICE).
