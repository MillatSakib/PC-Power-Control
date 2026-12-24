# PC Power Control — Android App

Native Kotlin + Jetpack Compose Android client (`com.kovence.powercontrol`) for controlling your PC power button and monitoring live hardware telemetry via the encrypted Node.js backend and NodeMCU ESP8266.

## Screenshots (Real App UI)

![PC Power Control Real Android App UI Showcase](../docs/app-ui-showcase.png)

| Power Control | Restart Mode (`D6`) | Force Shutdown (Hold) | UPS & Power Call Alerts |
|---|---|---|---|
| <img src="../docs/screenshots/dashboard-online.png" width="185" alt="Online Power Dashboard" /> | <img src="../docs/screenshots/dashboard-restart.png" width="185" alt="Restart Mode Tab" /> | <img src="../docs/screenshots/dashboard-force-shutdown.png" width="185" alt="Force Shutdown Mode" /> | <img src="../docs/screenshots/dashboard-ups-alerts.png" width="185" alt="Expanded UPS and Power Call Alerts" /> |

| Incoming Call Alert | Low-Batt Auto-Shutdown | Live Telemetry & Logs | PC-ON Guard Dialog |
|---|---|---|---|
| <img src="../docs/screenshots/incoming-call-alert.png" width="185" alt="Incoming Power Alert Call Screen" /> | <img src="../docs/screenshots/dashboard-auto-shutdown.png" width="185" alt="Low Battery Auto-Shutdown Countdown" /> | <img src="../docs/screenshots/dashboard-telemetry.png" width="185" alt="Live Telemetry and History" /> | <img src="../docs/screenshots/confirm-dialog-pc-on.png" width="185" alt="PC ON Safety Dialog" /> |

| Sign In (with Config Tab) | Config Controller (Logged Out) | Config Controller (Remote + Local) | Offline Fail-Safe |
|---|---|---|---|
| <img src="../docs/screenshots/login-clean.png" width="185" alt="Sign In Screen with Config Controller Tab" /> | <img src="../docs/screenshots/config-nodemcu.png" width="185" alt="Config Controller Provisioning Screen" /> | <img src="../docs/screenshots/config-nodemcu-remote.png" width="185" alt="Logged-in Config Controller Remote Controls" /> | <img src="../docs/screenshots/dashboard-offline.png" width="185" alt="Offline Fail-Safe State" /> |

## Features
- **Environment-driven Configuration**: Reads `API_BASE_URL`, `APP_PAYLOAD_KEY_HEX`, `APP_KEY_ID`, and `DEFAULT_DEVICE_ID` from OS env vars, `AndroidAPP/.env`, or `local.properties` into `BuildConfig` (never hardcoded in Kotlin).
- **Mandatory AES-256-GCM Encryption**: Every REST request/response and WebSocket frame is AES-256-GCM encrypted with method/path/channel AAD binding, timestamps, nonces, and per-session 256-bit keys.
- **Persistent 30-Day Rolling JWT Login**: Stored encrypted via Android Keystore (`AES/GCM/NoPadding`). Login screen stays clean with zero exposed URL, crypto, or protocol metadata.
- **Power, Restart & Force Shutdown (3 Tabs)**:
  - **`Power` mode**: Single tap triggers `500 ms`, `600 ms` (default), or `700 ms`. Always shows a color-matched amber warning dialog (`Pulse Anyway` / quiet `Cancel`) whenever **`PC is ON`**.
  - **`Restart` mode** (`500 / 600 / 700 ms`, shares relay mutex & `2s` cooldown):
    - **PC ON**: Hold `5s` (amber fill ring) → opens confirm dialog → sends `RESTART`.
    - **PC OFF**: Tap → warning dialog → confirm → unlocks dedicated `5s` hold-to-fill Restart button.
  - **`Force SD` mode**: Press and hold for **`4s`**, **`6s`** (default), or **`8s`**. Circular red progress ring fills smoothly with haptic feedback; releasing early cancels immediately, and 100% sends one idempotent `FORCE_SHUTDOWN` command + completion **Toast**.
- **Always-On UPS & Power Call Alerts** (self-hosted, no Firebase):
  - Dashboard **`UPS & Power Call Alerts`** toggle (synced to `Backend/data/preferences.json` + local cache for reboot auto-start).
  - Persistent `PowerMonitorService` (`foregroundServiceType="specialUse"`) + `BootReceiver` (`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`) + `AlarmManager` watchdog (`15 min`, `3s` on task swipe).
  - Full-screen `IncomingAlertActivity` rings phone's default ringtone (`USAGE_NOTIFICATION_RINGTONE`, respects Silent/Vibrate) up to `60s`. **Answer** plays matching voice MP3 from **`res/raw/`** once (`electricity_disconnect.mp3`, `charge_finish_voice.mp3`, `pc_off_voice.mp3`) and auto-closes; **Decline** stops; **60s Missed** posts a persistent missed-alert notification with exact event details & AM/PM time.
  - Includes **`Test Alert Call`** buttons (`Outage` / `Low Batt` / `PC Off`) inside **`Config Controller`**.
  - UI strictly abstracts hardware as **`Controller`** (never exposes microcontroller name).
  - Rollover-safe uptime formatter (`s`, `m`, `h`, `d`, `mo`, `y`).
- **Clean, Zero-Jank Telemetry UX**:
  - Shows **`Syncing...` / `Loading...`** on cold launch until the first real server snapshot arrives (never falsely flashes `Controller Offline`).
  - **Toast-only** transient feedback for command completions, errors, and outdated-server detection (zero sticky inline banners).
  - Decluttered dashboard (no protocol badge/footer jargon), 12-hour **AM/PM** timestamps (`ThreadLocal<SimpleDateFormat>`), cached WebSocket session key, and draw-phase `PulsingDot` / `ForceShutdownRing` animations.
  - Live PC state (`ON`/`OFF`/`UNKNOWN`), LDR threshold track, 5-bar Wi-Fi signal tower (`Best`/`Good`/`Fair`/`Low`/`Poor`), uptime (`s`/`m`/`h`/`d`/`mo`/`y`), `NTP` clock, **`FREE HEAP` red (used) / green (free) bar** (`KB` + `% free`), and command audit history. Auto-disables and clears stale metrics when Controller goes offline (`3s` watchdog).
- **NodeMCU Wi-Fi & Hotspot Configuration (`Config NodeMCU`)**:
  - Accessible both as a **`Sign In | Config NodeMCU`** tab when **logged out** and via the **Tune/Settings icon** in the **Dashboard** header when **logged in**.
  - Binds HTTP requests directly to the phone's Wi-Fi `Network` via `ConnectivityManager` so `http://192.168.4.1` works reliably even when **Mobile Data is ON**.
  - Scan nearby 2.4 GHz networks (async polling), enter SSID manually (preserves trailing spaces), save router Wi-Fi, update Hotspot SSID & WPA2 password (`8–63` chars), and reset forgotten Hotspot credentials locally or **remotely** from the Dashboard (`ENABLE_AP` / `RESET_AP` / `DISABLE_AP`).
  - **Scoped Release Cleartext Exception**: `network_security_config.xml` enforces HTTPS/WSS globally (`cleartextTrafficPermitted="false"`) and allows plain HTTP strictly for `192.168.4.1` only.
- **Release TLS Enforcement**: Release builds disallow cleartext HTTP/WS for all internet domains.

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
