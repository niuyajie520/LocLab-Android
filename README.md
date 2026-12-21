# LocLab (位置工坊) 1.5.4 — Clean Native Kotlin Rewrite

Clean, maintainable Android (Kotlin + Gradle) rewrite of **LocLab (`com.loclab.freelocation`)** preserving all core features, faithful teal Material UI, **NOROOT + full Magisk ROOT + LSPosed/Vector Xposed module** architecture, and keyless **OpenStreetMap (`osmdroid`)** maps — with **zero** ads, payment/Stripe SDKs, login/paywalls, or obfuscated baggage.

## Key Metrics
- **Package**: `com.loclab.freelocation`
- **Version**: `1.5.4` (`versionCode 1704`)
- **SDK**: `minSdk 24` / `compileSdk 34` / `targetSdk 34`
- **APK Size**: **5.7 MB** (down from 32.4 MB in v1.5.3)
- **Signing Keystore**: `keystore/dev.keystore` (alias `loclab`, original `CN=LocLab` SHA-256 `f951a906155bfa2b49874f23210d7601231e89ce72e2a6d60529094500282da1`)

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

Override signing via env vars for production release:
`LOCLAB_STORE_PASSWORD`, `LOCLAB_KEY_ALIAS`, `LOCLAB_KEY_PASSWORD`.

## LSPosed / Vector Setup (Optional Stealth & Per-App Hooks)
1. Install `LocLab_1.5.4_clean.apk` on a Magisk / KernelSU rooted phone.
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
