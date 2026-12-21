# LocLab (位置工坊) 1.5.7 — Clean Native Kotlin Rewrite

## 下载 / Download
到 [Releases](https://github.com/niuyajie520/LocLab-Android/releases/latest) 下载最新 `LocLab-1.5.7.apk`。

> 从 1.5.5 起换了新的签名证书。手机上装过旧版（1.5.4 及以前）的，需要先卸载旧版再安装。

Clean, maintainable Android (Kotlin + Gradle) rewrite of **LocLab (`com.loclab.freelocation`)** preserving all core features, faithful teal & Pixel Material 3 UI, **NOROOT + full Magisk ROOT + LSPosed/Vector Xposed module** architecture, and keyless **AMap / Google Maps / OpenStreetMap (`osmdroid`)** maps — with **zero** ads, payment/Stripe SDKs, login/paywalls, or obfuscated baggage.

## Key Metrics
- **Package**: `com.loclab.freelocation`
- **Version**: `1.5.7` (`versionCode 1707`)
- **SDK**: `minSdk 24` / `compileSdk 35` / `targetSdk 35`
- **APK Size**: ~3 MB (R8 shrunk)
- **Signing**: release key is kept outside the repo (see *Build*)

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

## Architecture
```text
app/src/main/java/com/loclab/freelocation/
├── LocLabApp.kt                        # App init, locale, osmdroid cache
├── data/
│   ├── model/Models.kt                 # Domain models (RunMode, Location, Route, WiFi, TargetApp, Snapshot)
│   ├── store/LocLabPrefs.kt            # SharedPreferences wrapper
│   ├── store/LocLabDatabase.kt         # SQLite CRUD + JSON backup export/import
│   └── parser/CoordinateParser.kt      # WGS84 lat,lng, S-Code, geo:/Google Maps URLs, GPX
├── util/
│   ├── GeoMath.kt                      # Haversine distance, bearing, route interpolation, joystick step
│   └── OsmHelper.kt                    # Keyless OpenStreetMap config & Geocoder helpers
├── engine/
│   ├── MockEngine.kt                   # Engine interface & EngineResult
│   ├── NoRootMockEngine.kt             # LocationManager test providers (gps/network/fused, API 31+ aware)
│   ├── RootShell.kt                    # su/suu runner, Magisk/KernelSU/LSPosed/Vector & SELinux control
│   ├── RootMockEngine.kt               # ROOT engine + RootHookBridge (XSharedPreferences + JSON bridge)
│   ├── MockEngineController.kt         # StateFlow orchestrator
│   ├── MockLocationService.kt          # Foreground location service (single + route simulation)
│   ├── JoystickOverlayService.kt       # 360° floating joystick overlay
│   └── ExternalApiReceiver.kt          # ADB/external broadcast API (opt-in via Settings)
├── xposed/
│   ├── LocLabXposedStatus.kt           # Pure Kotlin active-check target (zero Xposed deps)
│   └── LocLabXposedModule.kt           # LSPosed/Vector/Xposed hooks (Location, WiFi, GNSS, SIM, Targeted)
└── ui/
    ├── MainActivity.kt                 # Drawer + extended teal header + overlapping FAB
    ├── home/MockLocationFragment.kt    # Target card, history, search, RunMode/Auth flow
    ├── route/MockRouteFragment.kt      # Route stepper, live progress, speed/repeat, history
    ├── wifi/MockWifiFragment.kt        # Mock WiFi profiles (ROOT bridge)
    ├── targeted/                       # Per-app targeted scoping & app picker
    ├── view/                           # Live GPS (OSM), Nearby Cell, Nearby WIFI
    ├── map/                            # MapPickerActivity & EditLocationActivity (OSM)
    ├── dialogs/                        # ImportLocationDialog & CaptureLocationDialog
    └── settings/                       # SettingsActivity & RootDiagnosticsActivity

xposed-stub/                            # compileOnly Xposed API stubs (not bundled in APK)
```

## Build (macOS / Linux / Windows)
Requirements: JDK 17 + Android SDK (`platforms/android-34`, `build-tools/34.0.0`).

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
