# PC Power Control — Backend (Node.js)

Encrypted Node.js Express 5 + `ws` + `mqtt` backend bridging the **Android app** (`com.kovence.powercontrol`) and **NodeMCU ESP8266** (MQTTS QoS 2).

## Key Features
- **Mandatory AES-256-GCM Payload Encryption**: Separate 256-bit keys for MQTT (`MQTT_APP_KEY_HEX`) and Android app (`APP_PAYLOAD_KEY_HEX`), per-session random 256-bit `sessionKey` after login, AAD binding, timestamp validation, and nonce replay cache.
- **Exactly-Once Relay Control**:
  - `POST /api/device/power` — normal `POWER_PULSE` strictly clamped to **`500–700 ms`** (default `600 ms`).
  - `POST /api/device/restart` — `RESTART` strictly clamped to **`500–700 ms`** (default `600 ms`), sharing the exact same relay mutex & `2s` cooldown with `POWER_PULSE`/`FORCE_SHUTDOWN`.
  - `POST /api/device/force-shutdown` — `FORCE_SHUTDOWN` strictly clamped to **`4000–8000 ms`** (default `6000 ms`) with dynamic ACK timeout (`durationMs + 8s`).
  - `POST /api/device/hotspot` — remote hotspot control (`ENABLE_AP`, `RESET_AP`, `DISABLE_AP`) via encrypted QoS 2 command without touching the relay mutex or cooldown.
  - `POST /api/device/ups/simulate` — sends encrypted test `ups_alert` (`POWER_OUTAGE` | `BATTERY_LOW` | `PC_OFF`) over WebSocket for end-to-end call alert verification.
  - **UPS & `PC_OFF` Alert Engine**: forwards `upsEvent` telemetry flags (`POWER_OUTAGE` / `BATTERY_LOW` / `PC_OFF`) and auto-detects unexpected `PC ON -> OFF` transitions outside the `2 min` manual-action grace window, with `60s` same-event dedup. Broadcasts `{ type: "ups_alert", ... }` only when `upsAlertsEnabled` is ON (or simulated).
  - Telemetry now also tracks `apActive` (bool) and `apSec` (remaining on-demand hotspot seconds).
  - Shared UUID `idempotencyKey`, active-command mutex (`409`), cooldown lock (`429`), offline rejection (`503`), MQTT `QoS 2`, `clean: false`, `retain: false`, and `bootId`-bound LWT.
- **3-Second Offline Heartbeat Watchdog**: Automatically transitions offline on silent unplug/Wi-Fi loss (`DEVICE_HEARTBEAT_TIMEOUT_MS=3000`), clears stale telemetry, fails in-flight commands, and broadcasts via WebSocket.
- **Auth & Persistent JSON State**:
  - `scrypt` + random salt password verification with `crypto.timingSafeEqual` and brute-force lockout (`5 attempts / 60s -> 5 min lockout`).
  - **HS256 Access JWT (1h)** + **30-day rolling Refresh JWT** persisted in `data/sessions.json`.
  - User preferences (`pulseDurationMs`, `restartDurationMs`, `forceShutdownDurationMs`, `safetyConfirmEnabled`, `upsAlertsEnabled`, `alertPowerOutageEnabled`, `alertBatteryLowEnabled`, `alertPcOffEnabled`, `autoShutdownOnLowBattery`) persisted in `data/preferences.json`. Auto-syncs `SET_AUTO_SHUTDOWN` to the Controller when online.
- **Health Endpoint**: `GET /api/health` (not `/health`).

## Local Setup & Tests
```bash
npm install
npm run gen-keys
cp .env.example .env
./scripts/gen-mqtt-certs.sh <YOUR_PC_LAN_IP>
docker compose up -d mosquitto
npm run dev
```
Run automated tests (`9/9` covering AES-GCM, REST+WS, idempotency, rate limit/replay, 30d JWT refresh, JSON preferences, watchdog, force shutdown, remote hotspot control, restart mutex, and UPS alert/grace window):
```bash
npm test
```

## Production Deployment (VPS + Docker Compose + Nginx)
1. Generate fresh keys & server cert for your MQTT subdomain:
   ```bash
   npm run gen-keys
   ./scripts/gen-mqtt-certs.sh mqtt.<your-domain>
   ```
2. Populate `mosquitto/passwd` for `backend` and `nodemcu-pc-01` matching `mosquitto/acl.conf`, owned by `1883:1883` (`chmod 0600`).
3. Configure `.env`:
   - `NODE_ENV=production` (server refuses to boot with sample keys or missing `JWT_SECRET` < 32 chars)
   - `TRUST_PROXY=true` (required behind Nginx so rate limiting uses the real client IP)
   - Strong `ADMIN_PASSWORD`, `MQTT_PASSWORD`, `JWT_SECRET`, `MQTT_APP_KEY_HEX`, `APP_PAYLOAD_KEY_HEX`
4. Start the stack (`docker-compose.yml` binds strictly to `127.0.0.1:${PORT:-3100}:${PORT:-3100}` so Docker never bypasses UFW):
   ```bash
   docker compose up -d --build
   ```
5. Allow only `80`, `443` (Nginx HTTPS/WSS → `127.0.0.1:3100`), and `8883` (MQTTS) in UFW — keep `3100` and `1883` closed.
6. Verify:
   ```bash
   curl https://api.<your-domain>/api/health
   openssl s_client -connect mqtt.<your-domain>:8883 -CAfile mosquitto/certs/ca.crt </dev/null
   ```

## Security Notes
- Never commit `.env`, `data/`, `mosquitto/passwd`, `mosquitto/certs/*.key`, or `mosquitto/certs/*.crt`.
- Keep `MQTT_APP_KEY_HEX` identical to `NodeMCU/pc_power_control/secrets.h`.
- Keep `APP_PAYLOAD_KEY_HEX` identical to `AndroidAPP/.env`.
