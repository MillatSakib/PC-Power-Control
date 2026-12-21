# PC Power Control — Android App

Native Kotlin + Jetpack Compose Android client (`com.kovence.powercontrol`) for controlling your PC power button and monitoring live hardware telemetry via the encrypted Node.js backend and NodeMCU ESP8266.

## Screenshots (Real App UI)

![PC Power Control Real Android App UI Showcase](../docs/app-ui-showcase.png)

| Online Control | Live Telemetry & History | Offline Fail-Safe |
|---|---|---|
| <img src="../docs/screenshots/dashboard-online.png" width="220" alt="Online Dashboard" /> | <img src="../docs/screenshots/dashboard-telemetry.png" width="220" alt="Live Telemetry and History" /> | <img src="../docs/screenshots/dashboard-offline.png" width="220" alt="Offline Fail-Safe State" /> |

## Features
- **Environment-driven Configuration**: Reads `API_BASE_URL`, `APP_PAYLOAD_KEY_HEX`, `APP_KEY_ID`, and `DEFAULT_DEVICE_ID` from OS env vars, `AndroidAPP/.env`, or `local.properties` into `BuildConfig` (never hardcoded in Kotlin).
- **Mandatory AES-256-GCM Encryption**: Every REST request/response and WebSocket frame is AES-256-GCM encrypted with method/path/channel AAD binding, timestamps, nonces, and per-session 256-bit keys.
- **Persistent 30-Day Rolling JWT Login**: Stored encrypted via Android Keystore (`AES/GCM/NoPadding`). Login screen stays clean with zero exposed URL, crypto, or protocol metadata.
- **Power Pulse & Force Shutdown**:
  - **`Power Pulse` mode**: Single tap triggers `500 ms`, `600 ms` (default), or `700 ms` with optional `Confirm before press` toggle.
  - **`Force Shutdown` mode**: Press and hold for **`4s`**, **`6s`** (default), or **`8s`**. A circular red progress ring fills smoothly around the button with haptic feedback; releasing early cancels immediately, and reaching 100% sends one idempotent `FORCE_SHUTDOWN` command.
- **Offline-Safe Telemetry**: Live PC state (`ON`/`OFF`/`UNKNOWN`), LDR threshold track, 5-bar Wi-Fi signal tower (`Best`/`Good`/`Fair`/`Low`/`Poor`), uptime, `NTP` clock, `Free Heap` (`KB` + `% free`), and command audit history. Auto-disables and clears stale metrics when NodeMCU goes offline (`3s` watchdog).
- **Release TLS Enforcement**: Release builds disallow cleartext HTTP/WS (`cleartextTrafficPermitted="false"`).

## Configuration (`AndroidAPP/.env`)
```bash
cp .env.example .env
```
- **Production VPS (Nginx HTTPS/WSS on port 443 — no port needed):**
  ```env
  API_BASE_URL=https://api.<your-domain>
  APP_KEY_ID=a1
  APP_PAYLOAD_KEY_HEX=<matching VPS Backend/.env>
  DEFAULT_DEVICE_ID=pc-01
  ```
- **Local Emulator:** `API_BASE_URL=http://10.0.2.2:3100`
- **Physical Phone on LAN:** `API_BASE_URL=http://<YOUR_PC_LAN_IP>:3100`

*(Keep `.env` out of Git — already listed in `.gitignore`.)*

## Build & Test
```bash
./gradlew testDebugUnitTest assembleDebug
```
If VS Code's Red Hat Java extension interferes with `jlink`, specify JDK 21 explicitly:
```bash
JAVA_HOME=/home/sakib/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2 ./gradlew testDebugUnitTest assembleDebug
```
Or override env vars without editing `.env`:
```bash
API_BASE_URL=https://api.<your-domain> APP_PAYLOAD_KEY_HEX=<64-hex> ./gradlew assembleDebug
```
