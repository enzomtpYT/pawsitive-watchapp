# Pawsitive WatchApp ⌚

[![Protocol](https://img.shields.io/badge/Protocol-WebSocket%20%2B%20REST-00897B)](https://github.com/enzomtpYT/pawsitive)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Status](https://img.shields.io/badge/Status-Wear%20OS%20Client%20Ready-success)](https://github.com/enzomtpYT/pawsitive)

**Pawsitive WatchApp** is the standalone Wear OS companion client (optimized for Wear OS Smartwatch and Wear OS 4.0/5.0+) for the [Pawsitive](https://github.com/enzomtpYT/pawsitive) health ecosystem. It samples continuous biometrics (heart rate and battery level), lets users configure sampling intervals (`Realtime`, `1s`, `2s`, `5s`, `10s`, `30s`, `60s`), runs reliably in the background via a health foreground service, and streams live telemetry directly to the Pawsitive Backend or buffers samples offline.

> [!WARNING]
> **AI-Generated ("Vibecoded") Software:** This project has been heavily vibecoded with AI assistance. It has **not** undergone a formal security audit and may contain bugs, architectural flaws, or security vulnerabilities. Use at your own risk and review the code before relying on it in production or with sensitive data.

---

## 1. Key Capabilities

- **Background Health Foreground Service (`FOREGROUND_SERVICE_TYPE_HEALTH`)**:
  Uses Android Health Services (`MeasureClient`) + direct `Sensor.TYPE_HEART_RATE` PPG listener with a partial wake lock and ongoing status notification so measurements continue uninterrupted when the screen turns off.
- **Configurable Measurement & Upload Cadence**:
  Interactive Wear OS `ScalingLazyColumn` picker supporting:
  - `Realtime` & `Every 1s`: Persistent low-latency WebSocket streaming (`ws(s)://.../api/v1/data/real_time`).
  - `Every 2s`, `5s`, `10s`, `30s`, `60s`: Throttled HTTP REST ingestion (`POST /api/v1/data`).
- **6-Digit Standalone Watch Pairing Handshake**:
  Generate a 6-digit code directly on the watch screen and approve it in the Pawsitive WebUI (`Heart Rate` tab) to automatically provision the server URL and a scoped `paw_pat_...` Personal Access Token.
- **Offline SQLite Queue (`TelemetryBufferDatabase`)**:
  Buffers heart rate and battery samples locally during Wi-Fi / LTE drops and flushes them in chronological order upon reconnection.

---

## 2. Wire Specification & Protocol

### A. Real-Time Telemetry Streaming (WebSocket)

Wearables establish an authenticated persistent WebSocket connection for sub-second live streaming to the web dashboard and time-series database.

- **Endpoint**: `ws://<host>:<port>/api/v1/data/real_time?access_token=<token>` (or `wss://`)
- **Authentication**: Bearer PAT (`paw_pat_...`) or JWT supplied via the `access_token` query parameter or `Authorization` handshake header. Required token scope: `data:heart_rate:write` / `telemetry:write`.

#### Sample Frame Payload (Client $\rightarrow$ Server):
```json
{
  "type": "heart_rate",
  "data": {
    "heart_rate": 78,
    "battery": 85
  },
  "measured_at": "2026-10-20T03:50:00Z"
}
```

#### Server Response / Acknowledgment:
```json
{
  "status": "ok",
  "received_at": 1729396200000,
  "heart_rate": 78
}
```

---

### B. Batch / Interval HTTP REST Ingestion

When operating in interval mode (`2s`..`60s`) or flushing offline queued readings, the watch pushes samples via HTTP POST.

- **Endpoint**: `POST /api/v1/data`
- **Headers**:
  ```http
  Content-Type: application/json
  Authorization: Bearer paw_pat_<token>
  ```
- **Request Body**:
```json
{
  "measured_at": 1729396335000,
  "data": {
    "heart_rate": 82,
    "battery_level": {
      "percent": 74
    }
  }
}
```

---

### C. 6-Digit Watch Pairing Handshake

1. **Watch Init**: `POST /api/v1/watch/pair/init` $\rightarrow$ `{"code": "482910", "expires_in": 600}`
2. **User Approval (WebUI)**: `POST /api/v1/watch/pair/approve` with `{"code": "482910", "device_name": "Wear OS Smartwatch"}`
3. **Watch Poll**: `GET /api/v1/watch/pair/poll/482910` $\rightarrow$ `{"status": "approved", "access_token": "paw_pat_...", "server_url": "https://..."}`

---

## 3. Implementation Roadmap

| Milestone | Target Platform | Tech Stack | Status |
|:---|:---|:---|:---:|
| **M1: Wire & Protocol Specification** | Specification & FastAPI test suite | RFC 6455 WebSocket, OpenAPI REST | ✅ Completed |
| **M2: Wear OS Client** | Android Wear OS 4.0+ (Wear OS Smartwatch) | Kotlin, Jetpack Compose for Wear OS, Health Services API, OkHttp | ✅ Completed |
| **M3: watchOS Client** | Apple watchOS 10.0+ | Swift, HealthKit, URLSessionWebSocketTask | 🟡 Planned |
| **M4: Offline Queue & Adaptive Rate** | Wear OS | SQLite buffer + configurable cadence (`Realtime`..`60s`) | ✅ Completed |

---

## 4. Building & Installing on Wear OS Smartwatch

> **CRITICAL — Wear OS Data Layer Identity & Signing**:
> `WatchApp` uses **`applicationId = "com.enzomtp.pawsitive"`** (matching the phone `App/`, while keeping Kotlin `namespace = "party.enzomtp.pawsitive.watch"`).
> To enable Bluetooth Phone ↔ Watch sync (automatic server URL push, Auto-Pair, wrist Quick Mood E2EE relay, and offline telemetry relay), **`WatchApp` and `App` MUST be signed with the exact same keystore** (e.g., `~/.android/debug.keystore` for local builds, or the same production release keystore via `key.properties` / `PAWSITIVE_KEYSTORE_*` env vars).

```bash
# Run unit tests and lint
./gradlew testDebugUnitTest lintDebug

# Build signed release APK matching the Phone App keystore
PAWSITIVE_KEYSTORE_PATH="$HOME/.android/debug.keystore" \
PAWSITIVE_KEYSTORE_PASSWORD="android" \
PAWSITIVE_KEY_ALIAS="androiddebugkey" \
PAWSITIVE_KEY_PASSWORD="android" \
./gradlew assembleRelease

# Install over Wireless ADB to Wear OS Smartwatch
adb install -r app/build/outputs/apk/release/app-release.apk
```

*Part of the [Pawsitive](https://github.com/enzomtpYT/pawsitive) open health ecosystem.*
