# Pawsitive WatchApp (`WatchApp`) – Strict AI Agent Guidelines & Architecture Rules

> **CRITICAL DIRECTIVE FOR ALL AI AGENTS (Gemini, Claude, Copilot, Cursor, etc.)**:
> This document defines the mandatory architectural invariants, security rules, privacy constraints, and protocol standards for the `WatchApp/` directory. **You must strictly obey every instruction in this file without exception.**

---

## 1. Project Identity & Architecture Mandate

- **Project Name**: **Pawsitive WatchApp** (`pawsitive-watchapp`).
- **Core Role**: Wearable companion client for the **Pawsitive** health ecosystem, sampling continuous biometrics (heart rate, RR intervals/HRV, daily steps, and battery level), quick wrist mood logging, Wear OS Tiles/Complications, and streaming live telemetry to the self-hosted Pawsitive Backend or queuing samples offline.
- **Wear OS Data Layer Identity & Signing Invariant (CRITICAL)**:
  - `WatchApp`'s Android `applicationId` MUST remain **`com.enzomtp.pawsitive`** (matching `App/android/app/build.gradle.kts`!) while its Kotlin source `namespace` stays `party.enzomtp.pawsitive.watch`.
  - Both `App/` and `WatchApp/` MUST be signed with the **exact same keystore** (local dev/install builds: `~/.android/debug.keystore`, alias `androiddebugkey`, pass `android`; production builds: identical release keystore configured via `key.properties` or `PAWSITIVE_KEYSTORE_*` env vars).
  - Google Play Services Wear OS Data Layer (`DataClient` / `MessageClient`) strictly enforces identical `applicationId` AND signing certificate between phone and watch — if either differs, Bluetooth server-URL sync (`/pawsitive/config`, `/pawsitive/request_config`), wrist Quick Mood check-ins (`/pawsitive/mood_checkin`), and offline telemetry relay (`/pawsitive/telemetry_relay`) are silently dropped by Android.
- **Submodule Coordination**: `WatchApp/` is an independent Git submodule wired to `https://github.com/enzomtpYT/pawsitive-watchapp`. Commit changes inside `WatchApp/` first with Conventional Commits before updating the parent monorepo pointer.

---

## 2. Security, Privacy & Protocol Invariants

Under NO circumstances may an AI agent introduce or suggest any of the following:

1. **Zero Third-Party Telemetry**: Strictly forbid third-party analytics, crash beacons, or phone-home trackers.
2. **Strict Brand Anonymity**: Never mention proprietary commercial wearable brands, streaming app names, or third-party broadcast widgets in code, comments, or documentation.
3. **100% Wire Protocol Compatibility**:
   - WebSocket streaming: `ws://<host>:<port>/api/v1/data/real_time?access_token=<token>`
   - HTTP batch ingestion: `POST /api/v1/data`
   - Token validation: `GET /api/v1/token/validate`
   - Latest reading query: `GET /api/v1/data/heart_rate/latest`
4. **Scoped Personal Access Tokens**:
   - Authentication must use Bearer PAT tokens with `paw_pat_` prefix or valid JWT tokens.
   - Required scopes: `data:write` / `heart_rate:write` for telemetry ingestion; `data:read` / `heart_rate:read` for telemetry queries.

---

## 3. Directory Structure & Roadmap

```
WatchApp/
├── docs/                            # Protocol specifications & telemetry schemas
├── README.md                        # Wire specification & platform roadmap
└── agents.md                        # Strict agent governance & coding standards
```

### Platform Milestones
- **M1: Wire & Protocol Specification**: Completed.
- **M2: Wear OS Client**: Kotlin + Health Services API + OkHttp WebSocket.
- **M3: watchOS Client**: Swift + HealthKit + URLSessionWebSocketTask.
- **M4: Offline Queue & Adaptive Sampling**: Local SQLite buffer with battery-aware adaptive duty cycle.

---

## 4. Pre-Submission Checklist for AI Agents

Before submitting or reporting any changes in `WatchApp/`, the AI Agent MUST verify:

1. [ ] All JSON payloads adhere strictly to the telemetry wire specification.
2. [ ] Zero proprietary brand names are referenced.
3. [ ] Personal Access Token authentication uses the `paw_pat_...` standard.
4. [ ] Documentation and specifications remain in sync with `Backend/src/api/v1/heart_rate.py`.
