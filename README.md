# PC Power Control

Remote, double-encrypted PC power button controller built with **NodeMCU ESP8266 (`HW-625`)**, **Eclipse Mosquitto (MQTTS QoS 2)**, **Node.js**, and a native **Android (Jetpack Compose)** app (`com.kovence.powercontrol`).

## How the System Works

![PC Power Control End-to-End System Architecture](docs/system-architecture.png)

> Editable vector source: [`docs/system-architecture.svg`](docs/system-architecture.svg)

```mermaid
flowchart LR
    A["Android App\n(com.kovence.powercontrol)"] <-->|"HTTPS + WSS (:443)\nAES-256-GCM + 30d JWT"| N["Nginx Reverse Proxy\n(Let's Encrypt SSL)"]
    N <-->|"127.0.0.1:3100"| B["Node.js Backend\n(Express 5 + ws)"]
    B <-->|"MQTTS (:8883 internal)\nAES-256-GCM + QoS 2"| M["Eclipse Mosquitto\nBroker"]
    M <-->|"MQTTS (:8883 public)\nTLS 1.2/1.3 + AES-256-GCM"| E["NodeMCU ESP8266\n(160 MHz)"]
    E -->|"Power Pulse (500–700 ms)\nForce Shutdown (4–8 s)"| R["Ch1 Relay -> PWR_SW"]
    E -->|"Restart Pulse (500–700 ms)\nD6 (shared mutex)"| RR["Ch2 Relay -> RESET_SW"]
    U["UPS Signal (10s / 2s)"] -->|"PC817 Optocoupler\n(Isolated GND)"| E
    L["LDR on Power LED\n(A0)"] --> E
```

## Key Features
- **Single-Shot Power Pulse**: `500 ms`, `600 ms` (default), or `700 ms` — strictly clamped on both backend and Controller.
- **PC Restart (`500–700 ms`, Mixed ON/OFF Guard)**: Dedicated **`Restart`** tab driving **`D6` (`GPIO12`)** (same Active-LOW relay type → `RESET_SW`, shares mutex & `2s` cooldown with Power Relay).
  - **PC ON**: Hold `5s` (circular amber fill ring) → opens confirmation dialog → confirms restart.
  - **PC OFF**: Tap → warning dialog → confirm → unlocks `5s` hold-to-fill Restart button.
- **Force Shutdown (Hold-to-Confirm)**: Dedicated **`Force SD`** mode with **`4s`**, **`6s`** (default), or **`8s`** options. Press and hold while the circular red progress ring fills; releasing early cancels immediately, and reaching 100% sends one idempotent `FORCE_SHUTDOWN` command and shows a completion **Toast**.
- **UPS & Power Call Alerts (Always-On Self-Hosted Service)**:
  - Toggle **`UPS & Power Call Alerts`** on the Dashboard (defaults ON for **`Electricity Outage`**, **`Low UPS Battery`**, **`Unexpected PC OFF`**, and **`Auto-Shutdown on Low Battery`** when switched ON — each individually configurable and synced in `Backend/data/preferences.json` + local cache for reboot auto-start).
  - Persistent `ForegroundService` (`specialUse`) + `BootReceiver` + `AlarmManager` watchdog listens on encrypted WebSocket without Firebase.
  - Rings phone's **default ringtone** (up to `60s`, respects Silent/Vibrate) with full-screen call UI on `POWER_OUTAGE` (`electricity_disconnect.mp3`), `BATTERY_LOW` (`charge_finish_voice.mp3`), or unexpected `PC_OFF` (`pc_off_voice.mp3`, suppressed for `2 min` after manual actions).
  - **Answer** stops ringtone, plays voice once, and auto-closes; **Decline** stops; **60s Missed** posts a persistent missed-alert notification with exact event details & AM/PM timestamp.
  - Includes **`Test Alert Call`** buttons inside **`Config Controller`** (`POST /api/device/ups/simulate`).
- **Rollover-Safe Uptime**: 64-bit millisecond accumulator on Controller (immune to 49.7-day `millis()` wrap) formatted as `s`, `m`, `h`, `d`, `mo`, and `y` in the Android app.
- **UPS Digital Input via PC817 Optocoupler (`D7` / `GPIO13`)**: 3.3V-safe `INPUT_PULLUP`, active-LOW, `50 ms` debounced pulse decoder (`10s ± 500ms` = `POWER_OUTAGE`, `2s ± 500ms` = `BATTERY_LOW`, `60s` cooldown). Wire **Pin 4 (`C`) → `D7`**, **Pin 3 (`E`) → NodeMCU `G`**, **Pins 1–2 (`A`/`K`)** to UPS signal + series resistor `R` with **separate isolated UPS GND** (no code change required!). On `BATTERY_LOW`, if the PC is `ON` and auto-shutdown is enabled, the Controller runs a **local 2-minute countdown** (works even if Wi-Fi/VPS is down!) and triggers a graceful `600 ms` Power Pulse.
- **Clean, Zero-Jank UI**: Minimal login screen (no exposed URL/crypto details), `"Controller"` hardware abstraction, **Toast-only** status/error/outdated-server feedback (no sticky banners), **red (used) / green (free) `FREE HEAP` bar**, `Syncing...` initial loading state, 12-hour **AM/PM** timestamps, and draw-phase `PulsingDot` / `ForceShutdownRing` animations (`0` idle recompositions/sec).
- **Wi-Fi & Hotspot Provisioning (`LittleFS` + SoftAP)**:
  - **Smart Auto-AP + On-Demand Hotspot** (`192.168.4.1`, WPA2-PSK, `max_connection=1`): turns ON automatically if router Wi-Fi drops (`> 15s`), on demand for `10 min` from the Dashboard, or by holding **`FLASH` (`D3`)** / external **`D5–G`** push switch for `2s`.
  - **In-App Configuration (`Config NodeMCU`)**: accessible both from a tab on the **Sign In** screen (logged out) and from the **Dashboard** header (logged in). Scan 2.4 GHz networks, change router Wi-Fi (preserves exact spaces), or update Hotspot SSID & password (`8–63` chars) authenticated via `X-Setup-Key`.
  - **Triple Reset Recovery**: Hold built-in **`FLASH` (`D3`/`GPIO0`)** or optional external push switch/jumper **`D5` (`GPIO14`) ↔ `G`** (`2s` = enable AP `10 min`, `5s` = reset Hotspot SSID/password, `10s` = full Wi-Fi + Hotspot reset), OR trigger **Remote Reset Password** from the logged-in Dashboard (`RESET_AP` over MQTTS QoS 2).
- **Double-Layer Encryption**:
  - **Transport**: HTTPS/WSS (`443` via Nginx + Let's Encrypt) for Android; **MQTTS (TLS 1.2/1.3 on `8883`)** with ECDSA P-256 CA verification for NodeMCU & Backend (plaintext `1883` disabled).
  - **Application**: Mandatory **AES-256-GCM** envelope bound to topic/method/path AAD, timestamps, nonces, and per-session 256-bit keys.
- **Exactly-Once Relay Safety**: MQTT QoS 2 + `cleanSession=false` + `retain=false` + Android UUID `idempotencyKey` + backend mutex/cooldown + NodeMCU `bootId` / `32`-entry `cmdId` ring buffer / `(sessionId, seq)` / `15s` NTP TTL `ReplayGuard`.
- **Real-Time Telemetry & 3s Offline Watchdog**: `1 Hz` heartbeats with `LDR`, 5-bar Wi-Fi signal tower (`Best`/`Good`/`Fair`/`Low`/`Poor`), uptime, `NTP` clock status, and `Free Heap` (`KB` + `% free`). Missing heartbeats for `> 3s` (or LWT) flip the app to `Offline`, clear stale metrics, and disable the button automatically.
- **Persistent State**: **HS256 Access JWT (1h)** + **30-day rolling Refresh JWT** (`Backend/data/sessions.json`), and synced JSON preferences (`Backend/data/preferences.json`).

## Android App UI (Real Screenshots)

![PC Power Control Real Android App UI Showcase](docs/app-ui-showcase.png)

| Sign In (with Config Tab) | Config Controller (Logged Out) | Config Controller (Logged In) |
|---|---|---|
| <img src="docs/screenshots/login-clean.png" width="210" alt="Sign In Screen with Config Controller Tab" /> | <img src="docs/screenshots/config-nodemcu.png" width="210" alt="Config Controller Provisioning Screen" /> | <img src="docs/screenshots/config-nodemcu-remote.png" width="210" alt="Logged-in Config Controller Remote Controls and Test Call" /> |

| PC-ON Safety Dialog | Low-Battery Auto-Shutdown | Offline Fail-Safe (3s Watchdog) |
|---|---|---|
| <img src="docs/screenshots/confirm-dialog-pc-on.png" width="210" alt="PC ON Safety Confirmation Dialog" /> | <img src="docs/screenshots/dashboard-auto-shutdown.png" width="210" alt="Low UPS Battery Auto-Shutdown Countdown" /> | <img src="docs/screenshots/dashboard-offline.png" width="210" alt="Offline Fail-Safe State" /> |

All individual captures live in [`docs/screenshots/`](docs/screenshots/).

## Hardware Wiring

![NodeMCU v3 HW-625 PC Power Control Wiring Diagram](NodeMCU/docs/wiring-diagram.png)

Full `HW-625` pin table, **PC817 optocoupler** isolated UPS wiring (`R` series resistor table), **`10 kΩ`** LDR divider notes, relay polarity (`active-LOW` vs `active-HIGH`), and multimeter checks are in [`NodeMCU/README.md`](NodeMCU/README.md#hardware-wiring).

## Project Layout
- [`NodeMCU/`](NodeMCU/README.md) — ESP8266 firmware (`160 MHz`, BearSSL MQTTS + AES-256-GCM, `POWER_PULSE` + `FORCE_SHUTDOWN`, `LittleFS` Wi-Fi/Hotspot provisioning + `D3`/`D5` hardware reset, `1 min OFF / 5s ON` LED heartbeat, LDR hysteresis).
- [`Backend/`](Backend/README.md) — Node.js Express + `ws` + `mqtt` backend (`127.0.0.1:3100:3100`, remote `ENABLE_AP`/`RESET_AP`/`DISABLE_AP` endpoint, persistent `./data` volume).
- [`AndroidAPP/`](AndroidAPP/README.md) — Native Kotlin + Jetpack Compose app (`com.kovence.powercontrol`, `Config NodeMCU` tab/screen with Wi-Fi network binding, Keystore JWT persistence, hold-to-fill force shutdown ring).

---

## Production VPS Setup (Nginx + Docker Compose + MQTTS)

### Port & Firewall Map
| Flow | Endpoint / Port | UFW Firewall |
|---|---|---|
| Android App → Nginx | `https://api.<your-domain>` (`443` HTTPS + WSS) | `ALLOW` (`80`, `443`) |
| Nginx → Node.js Backend | `http://127.0.0.1:3100` | **CLOSED** (localhost only) |
| NodeMCU → Mosquitto (MQTTS) | `mqtt.<your-domain>:8883` (TLS 1.2/1.3) | `ALLOW` (`8883/tcp`) |
| Plaintext MQTT | `1883` | **CLOSED** (disabled) |
| Backend → Mosquitto (internal) | `mqtts://mosquitto:8883` | Internal Docker network |

### 1. DNS & Firewall
Create two DNS `A` records pointing to your VPS public IP:
- `api.<your-domain>` → `<VPS_IP>`
- `mqtt.<your-domain>` → `<VPS_IP>`

Enable firewall rules:
```bash
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw allow 8883/tcp
sudo ufw enable
```

### 2. Server Setup (`Backend/`)
```bash
cd Backend
cp .env.example .env
npm run gen-keys                    # Generate unique 256-bit keys + JWT_SECRET
./scripts/gen-mqtt-certs.sh mqtt.<your-domain>
```
Create Mosquitto users matching `mosquitto/acl.conf` (replace placeholders with strong passwords):
```bash
mkdir -p mosquitto/data mosquitto/log
touch mosquitto/passwd
docker run --rm -v "$PWD/mosquitto:/mosquitto/config" eclipse-mosquitto:2 \
  mosquitto_passwd -b /mosquitto/config/passwd backend '<BACKEND_MQTT_PASSWORD>'
docker run --rm -v "$PWD/mosquitto:/mosquitto/config" eclipse-mosquitto:2 \
  mosquitto_passwd -b /mosquitto/config/passwd nodemcu-pc-01 '<DEVICE_MQTT_PASSWORD>'
sudo chown 1883:1883 mosquitto/passwd mosquitto/certs/server.key
sudo chmod 0600 mosquitto/passwd mosquitto/certs/server.key
```
Set these values in `Backend/.env`:
- `NODE_ENV=production`
- `TRUST_PROXY=true`
- `ADMIN_USERNAME` / strong `ADMIN_PASSWORD`
- Fresh `JWT_SECRET` (min 32 chars), `MQTT_APP_KEY_HEX`, `APP_PAYLOAD_KEY_HEX`, `MQTT_PASSWORD`

Start Mosquitto + Backend (`docker-compose.yml` binds strictly to `127.0.0.1:3100:3100`):
```bash
docker compose up -d --build
```

### 3. Nginx Reverse Proxy + Let's Encrypt SSL
Save as `/etc/nginx/sites-available/api.<your-domain>` (enable with symlink to `sites-enabled/`):
```nginx
server {
    listen 80;
    server_name api.<your-domain>;

    location /ws {
        proxy_pass http://127.0.0.1:3100/ws;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 86400;
    }

    location / {
        proxy_pass http://127.0.0.1:3100;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```
Enable & issue TLS certificate:
```bash
sudo ln -sf /etc/nginx/sites-available/api.<your-domain> /etc/nginx/sites-enabled/
sudo nginx -t && sudo systemctl reload nginx
sudo certbot --nginx -d api.<your-domain> --redirect
```

Verify both live endpoints:
```bash
curl https://api.<your-domain>/api/health
openssl s_client -connect mqtt.<your-domain>:8883 -CAfile Backend/mosquitto/certs/ca.crt </dev/null
```

### 4. Configure & Build Clients (Keep Secrets Local!)
- **Android App (`AndroidAPP/.env`, gitignored)**:
  - `API_BASE_URL=https://api.<your-domain>` (no port!)
  - `APP_PAYLOAD_KEY_HEX=<matching VPS Backend/.env>`
  - Build: `cd AndroidAPP && ./gradlew testDebugUnitTest assembleDebug`
- **NodeMCU (`NodeMCU/pc_power_control/secrets.h`, gitignored)**:
  - `WIFI_SSID` / `WIFI_PASSWORD` (2.4 GHz; match exact spaces — factory default, editable later from app hotspot!)
  - `AP_DEFAULT_SSID` / `AP_DEFAULT_PASSWORD` (WPA2 min `8` chars — used for initial hotspot & hardware/remote resets)
  - `MQTT_HOST "mqtt.<your-domain>"`, `MQTT_PORT 8883`
  - `MQTT_USERNAME "nodemcu-pc-01"`, `MQTT_PASSWORD "<DEVICE_MQTT_PASSWORD>"`
  - `MQTT_APP_KEY_HEX "<matching VPS Backend/.env>"`
  - `MQTT_CA_CERT` — copy full PEM from VPS `mosquitto/certs/ca.crt`
  - Upload + monitor:
    ```bash
    cd NodeMCU
    ~/.local/pio-venv/bin/pio run -t upload --upload-port /dev/ttyUSB0 && \
      ~/.local/pio-venv/bin/pio device monitor -p /dev/ttyUSB0 -b 115200
    ```

---

## Local Development Quick Start
1. `cd Backend && npm install && npm run gen-keys && ./scripts/gen-mqtt-certs.sh <YOUR_PC_LAN_IP>`
2. `docker compose up -d mosquitto && npm run dev`
3. Set `API_BASE_URL=http://10.0.2.2:3100` (emulator) or `http://<YOUR_PC_LAN_IP>:3100` (phone on LAN) in `AndroidAPP/.env`.
4. Set `MQTT_HOST "<YOUR_PC_LAN_IP>"` and local `ca.crt` in `NodeMCU/pc_power_control/secrets.h`.
5. Run backend tests anytime: `cd Backend && npm test`.
