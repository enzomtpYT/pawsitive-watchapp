# Pawsitive WatchApp ⌚

[![Protocol](https://img.shields.io/badge/Protocol-WebSocket%20%2B%20REST-00897B)](https://github.com/enzomtpYT/pawsitive)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Status](https://img.shields.io/badge/Status-Specification%20%26%20Roadmap-orange)](https://github.com/enzomtpYT/pawsitive)

**Pawsitive WatchApp** is the wearable companion client for the [Pawsitive](https://github.com/enzomtpYT/pawsitive) health ecosystem. It samples continuous biometrics (heart rate, RR intervals, SpO2, step count, and battery level) and streams live telemetry to the self-hosted Pawsitive Backend or batches samples when offline.

---

## 1. Wire Specification & Protocol

### A. Real-Time Telemetry Streaming (WebSocket)

Wearables establish an authenticated persistent WebSocket connection for sub-second live streaming to the web dashboard and time-series database.

- **Endpoint**: `ws://<host>:<port>/api/v1/data/real_time?access_token=<token>` (or `wss://`)
- **Authentication**: Bearer PAT (`paw_pat_...`) or JWT supplied via the `access_token` query parameter or `Authorization` handshake header. Required token scope: `data:write`.

#### Sample Frame Payload (Client $\rightarrow$ Server):
```json
{
  "type": "heart_rate",
  "data": {
    "heart_rate": 78,
    "rr_intervals_ms": [780, 775, 792],
    "steps": 4820,
    "spo2": 98,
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

### B. Batch / HTTP REST Ingestion

When outside Bluetooth/Wi-Fi range or operating in low-power duty cycle mode, the watch accumulates samples locally in flash memory and pushes them in batches via HTTP POST.

- **Endpoint**: `POST /api/v1/data`
- **Headers**:
  ```http
  Content-Type: application/json
  Authorization: Bearer paw_pat_<token>
  ```
- **Request Body**:
```json
{
  "data": {
    "heart_rate": 82,
    "steps": 5120,
    "spo2": 99,
    "battery": 74
  },
  "measured_at": "2026-10-20T03:52:15Z"
}
```
- **Response**: `201 Created` with stored telemetry ID and server timestamp.

---

### C. Token Validation & Identity Check

Before starting continuous streaming, the watch verifies its configured Personal Access Token or session credentials:

- **Endpoint**: `GET /api/v1/token/validate`
- **Headers**: `Authorization: Bearer paw_pat_<token>`
- **Response**:
```json
{
  "valid": true,
  "user_id": "usr_94f8a3c2-1200",
  "scopes": ["data:write", "data:read"]
}
```

- **Query Latest Biometrics**: `GET /api/v1/data/heart_rate/latest`

---

## 2. Implementation Roadmap

| Milestone | Target Platform | Tech Stack | Status |
|:---|:---|:---|:---:|
| **M1: Wire & Protocol Specification** | Specification & FastAPI test suite | RFC 6455 WebSocket, OpenAPI REST | ✅ Completed |
| **M2: Wear OS Client** | Android Wear OS 4.0+ (API 33+) | Kotlin, Android Health Services API, OkHttp WebSocket | 🟡 Planned |
| **M3: watchOS Client** | Apple watchOS 10.0+ | Swift, HealthKit, URLSessionWebSocketTask | 🟡 Planned |
| **M4: Offline Queue & Adaptive Rate** | Wear OS / watchOS | Room / SQLite with adaptive sampling (1 Hz active, 0.1 Hz resting) | 🟡 Planned |

---

## 3. Contributing & Architecture Invariants

- Wearable communication must respect token scoping: watch apps should only request `data:write` (or `data:read`) and must never be granted full account administrative or backup-import permissions.
- Telemetry streams must never transmit identifiable location data or third-party telemetry.
- All connections must support TLS (`wss://` / `https://`) in production environments.

*Part of the [Pawsitive](https://github.com/enzomtpYT/pawsitive) open health ecosystem.*
