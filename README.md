# S-Cross Dash (`scross-dash`)

**S-Cross Dash** (`ua.odesa.scrossdash`) is a native Android & Android Auto OBD-II telemetry cockpit and trip analytics companion built with **Kotlin**, **Jetpack Compose**, and the **AndroidX Car App Library**, tailored for the **2024 Suzuki S-Cross 1.4 BoosterJet 48V Mild Hybrid (`K14D`)**.

---

## Target Vehicle & Hardware

* **Vehicle:** 2024 Suzuki S-Cross, 1.4 BoosterJet Mild Hybrid (`K14D` engine, 6-speed automatic `6AT`, `48V` ISG starter-generator, `47 L` fuel tank).
* **OBD-II Adapter:** ELM327 v1.5 Bluetooth (`PIC18F25K80`) over **Classic Bluetooth SPP** (`UUID: 00001101-0000-1000-8000-00805F9B34FB`) using `ISO 15765-4 CAN 11/500` (`ATSP6`).
* **UI Language:** Ukrainian (`uk`) across both Android Auto and the phone companion app.

---

## Key Features

### 1. Android Auto Dashboard (`NavigationTemplate` + `Surface`)
Designed for high glanceability on 7" (`800x480`) head units in both **Coolwalk Split-Screen** and **Fullscreen** modes:
* **Coolwalk Split-Screen & Full-Height Layout (`SCrossDashboardScreen`, `BentoCanvasRenderer`):**
  * Strictly clamps horizontal bounds (`left`, `right`) and `bottom` to `visibleArea` in Split-Screen while capping the top inset (`minOf(area.top, 14f)`) so the compact `ActionStrip` never squishes the `2x2` Bento grid.
  * Single compact `ActionStrip` control to cycle theme (`Авто -> Ніч -> День`), with automatic sunset/sunrise dark mode via `SolarTwilightHelper` (`carContext.isDarkMode || SolarTwilightHelper.isNightNow()`).
  * Smooth 60 fps (`200 ms` animated) tap-to-expand detail overlays on all 4 cards with frame-rate-independent display smoothing, 2-tap (`3 s`) trip reset confirmation, and a full-screen high-contrast **Headlights Reminder** overlay (`25 s` auto-dismiss, `30 min` cooldown, plus AA notification fallback when off-screen).
* **4 Glanceable Bento Cards:**
  1. **Витрата та бак:** Large hero Trip Average Consumption (`л/100`), top-right live instant consumption badge (`л/г` stopped / `л/100` moving), remaining tank & estimated range (`Бак XX.X л • ~XXX км`), bottom micro fuel gauge, and a read-only **"На АЗС"** overlay (`Долити ~XX.X л` and UAH estimate).
  2. **Поїздка та 48V:** Trip distance (`км`), trip fuel cost (`грн`), live 48V status pill (`⚡ ПІДХВАТ`, `🔋 РЕКУП`, `🛑 СТОП`, `ДВЗ`), cumulative 48V fuel/money savings (`+мл / +л` & `грн`), and an expanded trip overlay with trip reset.
  3. **Оцінка водіння (Eco `0 -> 100`):** Toyota-style accumulative trip Eco Score combining acceleration smoothness, regen/coasting braking, and speed steadiness.
  4. **Бережливість до авто (Care `0 -> 100`):** Cold-start warm-up monitor (`< 70°C`), Anti-LSPI low-RPM high-boost protection, thermal/12V health monitoring, and post-boost turbo cool-down guidance (scoring freezes cleanly when `rpm < 300`).

### 2. Zero-Touch Fuel Tank & Real-Car Calibrated Math
* **MAF Fuel Rate (`TelemetryEngine`):** Computed from `PID 0x10` (MAF) and `PID 0x44` (Lambda, fallback `1.0`) using:
  $$\text{FuelRate}_{\text{L/h}} = \frac{\text{MAF} \times 3600}{14.7 \times \lambda \times 745} \times K_{\text{cal}}$$
  with default `mafCalibration = 1.00f` (verified within ~1.3% of the Suzuki S-Cross onboard trip computer on road tests).
* **Anti-Slosh `PID 0x2F` Anchoring:** Buffers only fresh 5-second `PID 0x2F` readings (`4` stationary samples to anchor, `5` for auto-refuel), maps S-Cross OEM float sensor saturation (`>= 93.0% -> 47.0 L`), prevents sloped-parking downward overwrites, and captures warm-up idle fuel into trip average (displayed from `>= 0.15 km`).

### 3. Phone Companion App (Jetpack Compose, Light & Dark Themes)
* **Adaptive Light & Dark Theme (`PhoneTheme`):** Supports `AUTO` (follows `isSystemInDarkTheme()`), `LIGHT`, and `DARK` modes.
* **Tab 1 — `Панель` (`PhoneDashboardScreen`):**
  * Live connection & telemetry overview, paired Bluetooth ELM327 device selector, and realistic **Demo Mode** for bench/DHU testing without a vehicle.
  * Settings dialog (`SettingsAndDialogs`): UA fuel price sync (Minfin), MAF calibration, tank calibration, theme mode, opt-in headlights reminder, optional `Suzuki CAR` Bluetooth auto-unpair on disconnect (AAWireless fix), Home Assistant webhook sync, Supabase Email/Password cloud backup, and OBD-II DTC scanner/decoder (`Mode 03`/`Mode 04`, multi-ECU `7E8`/`7E9`).
* **Tab 2 — `Аналітика` (`TripAnalyticsTab`):**
  * Period filters (`Тиждень`, `Місяць`, `Рік`, `Весь час`) and KPI summary (distance, fuel burned, total spend, `грн/км`, weighted `л/100км`, 48V savings, average Eco & Care scores).
  * 3 custom Compose `Canvas` charts with zero baseline & `rememberTextMeasurer()` axis labels (consumption dynamics, fuel spend vs 48V savings, Eco/Care trend).
  * SQLite trip & expense database (`TripDatabaseHelper` v3) with single-row upsert per trip, deletion confirmations, per-trip `.csv` export, and bulk `.zip` export/restore (`LogExporter`, `BackupRestoreParser`).
* **Tab 3 — `Витрати` (`ExpensesTab`):**
  * Expenses, maintenance, tire tracking, pending auto-refuel confirmations (`RefuelActionReceiver`), and GPS parking pin (`ParkingLocationHelper`).

### 4. Background Telemetry Service & Lifecycle
* **`ObdTelemetryService` & `CarBluetoothReceiver`:** Starts OBD-II polling immediately on Suzuki/AAWireless Bluetooth ACL connect (with `CarConnection` as backup), guarded by an ECU wake/idle watchdog and optional `Suzuki CAR` bond removal (`30 s` cooldown) to prevent AAWireless handoff conflicts.
* **Ignition-Off Finalization & Silent Summary (`TripNotificationHelper`):** Detects ECU sleep/ignition-off (`NO DATA`, `STOPPED`, etc. or low voltage), finalizes the trip in SQLite (discarding stationary-only `< 0.20 km` sessions while preserving updated tank liters), rotates CSV logs (`TelemetryCsvLogger`, `50`-file retention + bounded `system_events.log`), resets active trip metrics to `0.0 km`, and posts a silent arrival summary notification on channel `Підсумки поїздок`.

---

## Repository Structure

```text
app/src/
├── main/
│   ├── AndroidManifest.xml
│   ├── res/
│   │   ├── drawable/{ic_launcher_background.xml, ic_launcher_monochrome.xml, ic_stat_scross.xml}
│   │   ├── mipmap-*/                      # Adaptive tachometer launcher icons
│   │   ├── values/{strings.xml, themes.xml}
│   │   └── xml/{automotive_app_desc.xml, file_paths.xml, network_security_config.xml}
│   └── java/ua/odesa/scrossdash/
│       ├── SCrossApplication.kt           # Singleton dependency graph & headlights alert bridge
│       ├── MainActivity.kt                # Compose host, runtime BT permissions & edge-to-edge theming
│       ├── auto/
│       │   ├── SCrossCarAppService.kt     # Android Auto CarAppService entry point
│       │   ├── SCrossSession.kt           # Car App Session lifecycle & config dark-mode hooks
│       │   ├── SCrossDashboardScreen.kt   # NavigationTemplate, SurfaceCallback, 60fps loop & ActionStrip
│       │   └── BentoCanvasRenderer.kt     # Hardware-accelerated Canvas renderer, overlays & headlights modal
│       ├── data/
│       │   ├── SettingsRepository.kt      # SharedPreferences-backed reactive AppSettings & tank liters
│       │   ├── db/
│       │   │   ├── TripDatabaseHelper.kt  # SQLiteOpenHelper (v3) trips, expenses & maintenance schema
│       │   │   ├── TripRecord.kt          # Immutable trip archive entity
│       │   │   ├── TripRepository.kt      # StateFlow trip archive repository
│       │   │   ├── ExpenseModels.kt       # Expense, maintenance, tire & pending refuel models
│       │   │   └── ExpenseRepository.kt   # StateFlow expenses & pending refuel repository
│       │   ├── log/
│       │   │   ├── TelemetryCsvLogger.kt  # Per-session CSV logger (50-file retention) & system_events.log
│       │   │   ├── LogExporter.kt         # FileProvider CSV / bulk ZIP share exporter
│       │   │   └── BackupRestoreParser.kt # ZIP backup restore parser
│       │   └── network/
│       │       ├── SupabaseSyncClient.kt  # Supabase Email/Password cloud backup & restore
│       │       └── UaFuelPriceClient.kt   # Minfin UA fuel price scraper
│       ├── domain/
│       │   ├── TelemetryEngine.kt         # Fuel rate, 47L tank fusion, 48V savings, Eco/Care & headlights
│       │   ├── DtcDecoder.kt              # OBD-II DTC lookup decoder
│       │   ├── SolarCalculator.kt         # Civil twilight calculation
│       │   └── SolarTwilightHelper.kt     # Auto night-mode resolution for Android Auto
│       ├── model/
│       │   └── TelemetryModels.kt         # RawObdSnapshot, DashboardState, FuelTankInfo, AppSettings
│       ├── obd/
│       │   └── Elm327BluetoothManager.kt  # Classic BT SPP client, ELM327 AT init, PID loop & Demo Mode
│       ├── receiver/
│       │   ├── CarBluetoothReceiver.kt    # Suzuki / AAWireless ACL trigger & optional Suzuki CAR auto-unpair
│       │   └── RefuelActionReceiver.kt    # Notification actions for refuel & headlights dismissal
│       ├── service/
│       │   ├── ObdTelemetryService.kt     # Foreground OBD service with ECU wakeup/idle watchdog
│       │   ├── TripNotificationHelper.kt  # Silent arrival summaries & AA headlights alerts
│       │   ├── HomeAssistantSyncClient.kt # Home Assistant webhook telemetry push
│       │   └── ParkingLocationHelper.kt   # GPS parking pin helper
│       └── ui/
│           ├── PhoneTheme.kt              # Light & Dark Compose color palettes (LocalSCrossColors)
│           ├── PhoneDashboardScreen.kt    # Companion dashboard UI
│           ├── SettingsAndDialogs.kt      # Settings, DTC scanner, cloud sync & BT auto-unpair dialogs
│           ├── TripAnalyticsTab.kt        # Analytics charts, KPIs & SQLite trip archive UI
│           └── ExpensesTab.kt             # Expenses, maintenance & tire tracker UI
└── test/java/ua/odesa/scrossdash/
    ├── BentoCanvasVisualTest.kt           # Robolectric Skia visual & hitbox interaction tests (3 tests)
    └── VerificationTest.kt                # Unit tests for OBD, tank fusion, scores, alerts, SQLite & CSV (44 tests)
```

---

## Architectural Guardrails

1. **Preserve `NavigationTemplate` + `Surface` (`SCrossDashboardScreen`, `BentoCanvasRenderer`):** Android Auto Coolwalk only grants side-by-side Split-Screen placement alongside media widgets to `NAVIGATION` apps rendering via `NavigationTemplate` and `SurfaceCallback`.
2. **Classic Bluetooth SPP & Half-Duplex ELM327:** Keep Classic SPP (`RFCOMM`) with sequential `ATZ -> ATE0 -> ATL0 -> ATS0 -> ATH0 -> ATAT2 -> ATSP6` initialization (`PIC18F25K80` does not support BLE, and ELM327 requires waiting for the `>` prompt between commands).
3. **Preserve `mafCalibration = 1.00f`:** Empirically calibrated against Suzuki S-Cross 1.4 BoosterJet OEM trip computer readings.
4. **Canvas Allocations:** Pre-allocate `Paint`, `RectF`, and `Path` objects as fields on `BentoCanvasRenderer` rather than allocating inside `draw()`.
5. **Single Source of Truth:** Route telemetry mutations through `TelemetryEngine.state: StateFlow<DashboardState>` so Android Auto, phone UI, SQLite trips, and CSV logs stay consistent.

---

## Build, Test & Install

### Run Unit Tests & Build APKs
On Windows with non-ASCII user profile paths, point `GRADLE_USER_HOME` to an ASCII path (for example `B:\Android Auto Dash\.gradle_home`):
```powershell
$env:GRADLE_USER_HOME = "B:\Android Auto Dash\.gradle_home"
.\gradlew.bat testDebugUnitTest assembleDebug
```
Release builds enable R8 minification and resource shrinking (`app/proguard-rules.pro`) and automatically use `keystore.properties` (git-ignored) when present:
```powershell
.\gradlew.bat assembleRelease
```

### Install for Android Auto
Android Auto hides sideloaded navigation apps unless installed with `com.android.vending` as the installer package (or Unknown Sources enabled in Android Auto Developer Settings):
```powershell
adb install -r -i "com.android.vending" app\build\outputs\apk\debug\app-debug.apk
```

### Testing Without a Vehicle
1. Open **S-Cross Dash** on your phone and enable **Демо-режим (Demo Mode)**.
2. Connect to Android Auto Desktop Head Unit (`DHU`) to verify Split-Screen, Fullscreen, Light/Dark themes, and tap-to-expand overlays.
