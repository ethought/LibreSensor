<p align="center">
  <img src="app/src/main/res/drawable-nodpi/img_sensor_hero.jpg" alt="LibreSensor" width="720" />
</p>

<h1 align="center">LibreSensor</h1>

<p align="center">
  <strong>Direct Android CGM app for FreeStyle Libre 2 (Gen1 &amp; Gen2) and Libre 2+ sensors — NFC activation, BLE streaming, clinical analytics, and optional API sync.</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Protocol-Libre%202%20%26%202%2B%20(Gen1%2FGen2)-14B8A6?style=flat-square" alt="Libre 2 & 2+" />
  <img src="https://img.shields.io/badge/Storage-Local--First%20SQLite-0EA5E9?style=flat-square" alt="Local-First" />
</p>

> [!CAUTION]
> **Not a medical device.** LibreSensor is independent, open-source software built for informational and research purposes. It is not affiliated with or endorsed by Abbott. Always verify glucose values with an approved reader or blood glucose meter before making dosing or treatment decisions.

---

## Overview

LibreSensor talks directly to **FreeStyle Libre 2 (Gen1 & Gen2)** and **FreeStyle Libre 2+** patches over NFC and Bluetooth Low Energy with no companion bridge, cloud account, or proprietary SDK required. All readings are stored locally in SQLite, visualized on-device with clinical CGM metrics, and optionally forwarded to your own HTTP endpoint.

```text
FreeStyle Libre 2 / Libre 2+ sensor
  ├─ NFC (ISO 15693 / NfcV)
  │    ├─ Read patchInfo (0xA1) → auto-detect Gen1 vs Gen2 & 14d vs 15d lifetime
  │    ├─ Gen2: activate (0x1B), root slot (0x22), enable streaming (0x1E)
  │    └─ Gen1: activate (0x1B), streaming unlock (0x1E), decrypt FRAM calibration
  └─ BLE (FDE3 / F001 / F002)
       ├─ Gen2: Speck/CMAC challenge-response → encrypted 46-byte frames
       └─ Gen1: 12-byte streamingUnlockPayload → Gen1 cipher + FRAM factory calibration
             ↓
  Local SQLite store — deduplicated by (sensor_serial, record_id)
       ├─ Monitor tab: live readout, trend arrow, warm-up progress, interactive graph
       ├─ Insights tab: GMI, Estimated HbA1c, Time in Range, 24h AGP, %CV
       └─ Optional WorkManager uploader → user-configured HTTP endpoint
```

## Features

- **Direct NFC activation & onboarding**: Always-on foreground NFC Reader Mode activates newly applied Libre 2+ sensors and retrieves the BLE address and streaming provisioning record in a single tap.
- **Direct Gen2 BLE streaming**: Foreground service maintains the BLE connection, handles reconnect backoff, validates frame CRC16 checksums, and parses both near-real-time 1-minute trend values and 15-minute history backfill.
- **Monitor dashboard**:
  - High-contrast tabular readout in **`mmol/L`** or **`mg/dL`** with trend arrow, rate of change, freshness indicator, and zone badge.
  - Dedicated **60-minute warm-up** progress card with estimated ready time and warm-up signal preview.
  - Custom high-DPI interactive trend chart (`3H`, `6H`, `12H`, `24H`, `7D`) with shaded target-range band, zone-colored gradient curve, gap splitting, and touch-and-drag scrubbing tooltips.
  - 15-day sensor wear tracker and quick controls.
- **Clinical insights & A1C**:
  - Selectable windows (`24H`, `7D`, `14D`, `30D`, `90D`).
  - **GMI** (Glucose Management Indicator) and **Estimated HbA1c** (ADAG), displayed in both **`%`** and **IFCC `mmol/mol`**.
  - 5-zone **Time in Range** bar and breakdown (`Very Low`, `Low`, `In Range`, `High`, `Very High`).
  - **24-hour Ambulatory Glucose Profile (AGP)** chart plotting 10th–90th, 25th–75th, and 50th percentile curves.
  - Glycemic variability metrics: Mean, Standard Deviation (SD), `%CV`, Min, Max, and active sensor wear percentage.
- **Local-first with optional API sync**: Leave the endpoint blank to keep everything offline, or point it at your own server for automatic batched uploads with `Idempotency-Key` headers and retry/quarantine handling.

## Compatibility

| Sensor / Platform | Status | Notes |
| --- | --- | --- |
| FreeStyle Libre 2+ (Gen2 & Gen1) | Supported | Auto-detected via `patchInfo`; NFC activation, BLE streaming, 15-day wear |
| FreeStyle Libre 2 (Gen2 — US/AU/CA) | Supported | Gen2 Speck/CMAC protocol, 14-day wear |
| FreeStyle Libre 2 (Gen1 — EU/UK) | Supported | Gen1 NFC/BLE cipher + open-source FRAM factory calibration, 14-day wear |
| FreeStyle Libre 1 / Libre 3 | Not supported | Different hardware/protocol |
| Android 8.0+ (API 26–35) | Supported | Requires NFC + BLE hardware |

> [!NOTE]
> **Libre 2 (Gen1) calibration**: On Gen1 sensors, BLE frames contain raw sensor counts and temperature rather than pre-calibrated `mg/dL`. LibreSensor extracts factory calibration coefficients from decrypted FRAM during the NFC scan and applies the open-source temperature-compensated factory calibration model (no proprietary OOP2 binary is bundled).

## Clinical Formulas

Analytics in the **Insights** tab exclude warm-up, error, and test rows (`quality == "ok"` only):

- **GMI (%)** *(Bergenstal et al., 2018)*: `3.31 + 0.02392 * mean_mgdl`
- **Estimated HbA1c (%)** *(ADAG, Nathan et al., 2008)*: `(mean_mgdl + 46.7) / 28.7`
- **IFCC (`mmol/mol`)**: `(pct - 2.15) * 10.929`
- **Unit conversion**: `mmol/L = mg/dL / 18.0182`
- **Default target ranges**:
  - Standard: `3.9–10.0 mmol/L` (`70–180 mg/dL`)
  - Tight: `3.9–7.8 mmol/L` (`70–140 mg/dL`)
  - Very Low `< 3.0 mmol/L` (`< 54 mg/dL`), Very High `> 13.9 mmol/L` (`> 250 mg/dL`)
- **Glycemic variability**: `%CV = (SD / mean) * 100` (consensus stability target `≤ 36%`)

## Project Structure

| Package / File | Responsibility |
| --- | --- |
| `protocol/SensorTypeInfo.kt` | Classifies Libre 2 / 2+ (Gen1 vs Gen2, 14d vs 15d) from NFC `patchInfo` |
| `protocol/Gen1Crypto.kt` | Libre 2 (Gen1) NFC commands, FRAM decrypt, BLE unlock payload & frame decrypt |
| `protocol/CalibrationInfo.kt` | Extracts Gen1 FRAM calibration parameters and computes factory-calibrated glucose |
| `protocol/Gen2Crypto.kt` | Speck block cipher, CMAC KDF, CRC16, CTR stream, and BLE frame decryption |
| `protocol/Gen2Session.kt` | Stateful NFC/BLE Gen2 auth requests, reply verification, and session keys |
| `protocol/Gen2Parser.kt` | Decodes 46-byte decrypted BLE frames into trend + history `Reading` objects |
| `nfc/Gen2Nfc.kt` | ISO 15693 (`NfcV`) activation (`0x1B`), root slot, challenge, and streaming (`0x1E`) |
| `nfc/NfcOnboarding.kt` | Application-scoped NFC runner resilient to activity lifecycle changes |
| `ble/LibreBleClient.kt` | GATT client for `FDE3` / `F001` / `F002`, Gen2 BLE login, and frame reassembly |
| `service/SensorService.kt` | Foreground BLE service, wake lock, notifications, and exponential reconnect |
| `analytics/GlucoseAnalytics.kt` | GMI, eA1c, IFCC, 5-zone TIR, %CV, and 24-hour AGP percentile engine |
| `analytics/GlucoseUnits.kt` | `mmol/L` / `mg/dL` conversion, locale defaults, and trend arrow formatting |
| `ui/views/` | Custom Canvas views: `GlucoseChartView`, `TimeInRangeBarView`, `AgpChartView` |
| `data/ReadingStore.kt` | SQLite storage, deduplication, analytics queries, and upload queue state |
| `upload/UploadWorker.kt` | Optional WorkManager HTTP batch uploader with idempotency keys |

## Building from Source

### Requirements
- JDK 17
- Android SDK 35 (Android 15)
- Gradle 8.9 (included via `./gradlew`)

### Setup & Build

1. Create a `local.properties` file in the project root (ignored by git):

   ```properties
   sdk.dir=/path/to/your/android-sdk
   ```

2. Run unit tests and build the debug APK:

   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```

3. Install on a connected device via ADB:

   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Usage

1. Open **LibreSensor** and grant Bluetooth and notification permissions when prompted.
2. Hold your phone's NFC antenna steadily against your Libre 2+ sensor for 1–2 seconds (or tap **Scan / Activate (NFC)** first). Foreground Reader Mode intercepts the tag automatically to activate the sensor and extract BLE credentials.
3. Tap **Start monitoring** to connect directly over BLE and begin streaming 1-minute frames.
4. For newly activated sensors, live warm-up progress (`X / 60 min`) and a preview trace appear immediately; calibrated glucose readings and A1C/TIR analytics begin at minute 60.
5. Open the **Sensor** tab to switch between **`mmol/L`** and **`mg/dL`**, adjust your target range, view live diagnostics, or configure optional API uploads.

## Troubleshooting

- **Official app interference**: A Libre 2+ sensor generally supports one active BLE receiver at a time. Force-stop or disable Bluetooth permission for the official FreeStyle Libre app while using LibreSensor.
- **NFC scan drops or app chooser pops up**: Keep **LibreSensor** open in the foreground before tapping the sensor so Android Reader Mode intercepts the tag directly, and hold the phone still for 1–2 seconds until confirmation appears.
- **Background disconnects**: Exempt LibreSensor from Android battery optimizations when prompted so the foreground BLE service stays alive with the screen off.

## Optional HTTP Upload API

When an endpoint URL (`http://` or `https://`) is configured in the **Sensor** tab, `UploadWorker` posts batched JSON payloads:

```json
{
  "device_id": "00000000-0000-0000-0000-000000000000",
  "sensor": {
    "serial": "0000000000000000",
    "started_at": "2025-01-01T08:00:00Z",
    "expires_at": "2025-01-16T08:00:00Z"
  },
  "readings": [
    {
      "sensor_serial": "0000000000000000",
      "record_id": 120,
      "measured_at": "2025-01-01T10:00:00Z",
      "mgdl": 112,
      "trend_mgdl_per_min": -0.5,
      "trend_arrow": 3,
      "quality": "ok",
      "is_history": false,
      "wear_minutes": 120,
      "source": "libre2plus-direct"
    }
  ]
}
```

Request headers:
- `Authorization: Bearer <token>` *(when a token is configured)*
- `Idempotency-Key: <device_id>-<first_db_id>-<last_db_id>`

Servers should upsert by `(device_id, sensor_serial, record_id)` and accept out-of-order or duplicate backfill rows.

## Acknowledgments & License

- The Gen2 cryptographic and session layer is a Kotlin port of the public protocol description used in [Juggluco](https://github.com/j-kaltes/Juggluco) (GPL-3.0) and cross-checked against [DiaBLE](https://github.com/gui-dos/DiaBLE) (MIT).
- Licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE) for details.
