# LocLab (位置工坊) 1.5.5 — Clean Native Kotlin Rewrite

## 下载 / Download
到 [Releases](https://github.com/niuyajie520/LocLab-Android/releases/latest) 下载最新 `LocLab-1.5.5.apk`。

> 从 1.5.5 起换了新的签名证书。手机上装过旧版（1.5.4 及以前）的，需要先卸载旧版再安装。

Clean, maintainable Android (Kotlin + Gradle) rewrite of **LocLab (`com.loclab.freelocation`)** preserving all core features, faithful teal Material UI, **NOROOT + full Magisk ROOT + LSPosed/Vector Xposed module** architecture, and keyless **OpenStreetMap (`osmdroid`)** maps — with **zero** ads, payment/Stripe SDKs, login/paywalls, or obfuscated baggage.

## Key Metrics
- **Package**: `com.loclab.freelocation`
- **Version**: `1.5.5` (`versionCode 1705`)
- **SDK**: `minSdk 24` / `compileSdk 34` / `targetSdk 34`
- **APK Size**: ~6 MB
- **Signing**: release key is kept outside the repo (see *Build*)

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
