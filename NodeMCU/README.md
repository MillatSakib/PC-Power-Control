# PC Power Control — NodeMCU ESP8266 Firmware

Production-hardened ESP8266 firmware that supports **Power Pulse (`500–700 ms`, default `600 ms`)**, **Restart (`500–700 ms`, default `600 ms` on `D6`)**, and **Force Shutdown (`4–8 s`, default `6 s`)** exactly once per command, reads the PC's power LED via an **LDR sensor**, decodes **`D7` (`GPIO13`)** **3.3V-safe UPS digital-input pulses** with **offline 2-minute safe auto-shutdown**, and communicates over **MQTTS (TLS 1.2/1.3 on port 8883)** with **mandatory AES-256-GCM application-layer encryption**.

## Features
- **Double-Layer Encryption**:
  - **Transport layer**: `espMqttClientSecure` (BearSSL **TLS 1.2+**, strict CA verification via `setTrustAnchors` — no `setInsecure()`).
  - **Application layer**: Built-in BearSSL **AES-256-GCM** envelope encryption with topic + direction AAD binding and collision-free 12-byte IVs.
- **160 MHz CPU Clock**: Configured in [`platformio.ini`](platformio.ini) (`board_build.f_cpu = 160000000L`) for fast BearSSL MQTTS handshakes and AES-GCM crypto.
- **MQTT 3.1.1 QoS 2 + Exactly-Once Safety**:
  - Persistent session (`cleanSession = false`), non-retained commands (`retain = false`), encrypted Last Will (`bootId`-bound).
  - `ReplayGuard` enforces `bootId` match, 32-entry `cmdId` ring buffer, 8-entry `(sessionId, maxSeq)` monotonic tracking, NTP TTL expiry (`15 s`), and `2000 ms` hardware cooldown.
  - Non-blocking `millis()` relay shutoff (wrap-safe) guarantees the relay always returns `LOW` even if Wi-Fi drops mid-pulse.
- **Safe Boot GPIOs & Shared Mutex**:
  - `D2` (`GPIO4`, Right Pin 3) → **Power / Force Shutdown Relay** (`PWR_SW`, Active-LOW).
  - `D6` (`GPIO12`, Right Pin 9) → **Restart Relay** (`RESET_SW`, **same Active-LOW type**). Shares one non-blocking relay mutex & `2000 ms` cooldown with `D2` so Power and Restart never fire together.
  - `D7` (`GPIO13`, Right Pin 10) → **UPS Digital Input** (`INPUT_PULLUP`, debounced `50 ms`, boot-safe ignore-until-idle, `60s` cooldown): **`10s ± 500ms`** = `POWER_OUTAGE`, **`2s ± 500ms`** = `BATTERY_LOW` (arms local **`2 min`** graceful `600 ms` Power Pulse if PC is `ON`; auto-cancels on manual command or PC OFF — works even offline!). **MAX 3.3V logic only — never connect 5V/12V directly!**
- **Rollover-Safe 64-bit Uptime**: Uses `uint64_t` accumulator in `loop()` so `uptimeSec` never resets after the 32-bit `millis()` 49.7-day wrap.
- **LDR Power LED Detection**: 8x oversampled + EMA-smoothed ADC on `A0` sampled every `1 s` with hysteresis (default `100` ON / `50` OFF, editable live via Internet or Local Hotspot `POST /api/ldr` and saved in **EEPROM**) + `1500 ms` debounce (2 consecutive readings). Sends `1 Hz` heartbeats (QoS 1) and immediate state-change telemetry (QoS 2).
- **Hotspot Provisioning & Dual Hardware Reset (`wifi_config_portal.h`)**:
  - Persists router Wi-Fi (`staSsid`, `staPass`) and custom SoftAP (`apSsid`, `apPass`) credentials in **`LittleFS`** (`/net_config.json`), falling back cleanly to `secrets.h` defaults if missing or corrupt.
  - **Smart Auto-AP + On-Demand SoftAP** (`AP_ALWAYS_ON = false` default in `config.h` to preserve BearSSL MQTTS heap): starts `PowerCtrl-Setup` (`192.168.4.1`, WPA2-PSK, `max_connection = 1`) automatically if router Wi-Fi stays disconnected `> 15 s`, on demand for `10 min` via remote MQTT (`ENABLE_AP`), or via physical button hold.
  - **Authenticated Local HTTP JSON API (`192.168.4.1:80`)**:
    - `GET /api/ping` — unauthenticated connection check (`deviceId`, `apSsid`, `apRemainingSec`).
    - `GET /api/status`, `GET /api/scan` (async scan — non-blocking!), `POST /api/wifi`, `POST /api/ap` (`8–63` char WPA2 enforced), `POST /api/ap/reset`, `POST /api/ap/off`, `POST /api/ldr` (EEPROM-backed LDR thresholds or `reset: true`) — all require constant-time **`X-Setup-Key`** matching the current Hotspot password.
  - **Dual Reset Triggers (zero extra soldering required)**:
    - Built-in **`FLASH` button (`D3` / `GPIO0`, active-LOW after boot)** **AND** dedicated external push switch / jumper pin **`D5` (`GPIO14`, Right Pin 8) ↔ `G` (Right Pin 7)**.
    - Hold **`2s`** (1 blink): Enable Hotspot for `10 min`.
    - Hold **`5s`** (2 blinks → 5 blinks on release): Reset Hotspot SSID/password to `secrets.h` defaults (keeps router Wi-Fi intact).
    - Hold **`10s`** (4 blinks → 8 blinks on release): Full network reset (Hotspot + Router Wi-Fi back to `secrets.h` defaults).
    - Boot-safe: if a jumper is accidentally left shorted at power-on, it is ignored until released once.
- **Periodic Onboard LED Heartbeat**: Built-in LED (`D4`) stays **OFF for 1 minute**, turns **ON for 5 seconds**, and repeats continuously (plus non-blocking blink feedback on button holds).
- **Low Stack Usage**: Heavy buffers and BearSSL contexts live off the 4 KB ESP8266 continuation stack (`encryptToEnvelope()` frame is 96 bytes), and MQTT callbacks defer work safely to `loop()`.

---

## Hardware Wiring

![NodeMCU v3 HW-625 PC Power Control Wiring Diagram](docs/wiring-diagram.png)

| From (`NodeMCU v3 HW-625`, Antenna TOP) | Physical Pin | To | Wire Color | Notes |
|---|---|---|---|---|
| `A0` | **Left Pin 1** | Junction (LDR Leg 2 + `10 kΩ` Leg 1) | Blue | Analog ADC input (`0–1023`) |
| `G` (`GND`) | **Left Pin 2** | `10 kΩ` Resistor (`1/4W`) Leg 2 | Black | Pull-down resistor (brown–black–orange–gold) |
| `3V` (`3.3V`) | **Left Pin 11** | LDR Leg 1 | Red | Place LDR directly over PC Power LED |
| `D2` (`GPIO4`) | **Right Pin 3** | Relay 1 Power `IN1` (`Ch 1`) | Orange | Safe boot pin (no reset glitch); active-LOW default |
| `3V` (`3.3V`) | **Right Pin 6** | **Relay 1 `VCC` + Relay 2 `VCC` (shared)** | Red | `3.3V` supply (`VU`/5V unused — prevents optocoupled active-LOW relay latching ON!) |
| `G` (`GND`) | **Right Pin 7** | **Relay 1 `GND` + Relay 2 `GND` (shared)** | Black | Shared ground for both relay modules |
| `D5` (`GPIO14`) | **Right Pin 8** | Optional Reset Push Switch / Jumper (to `G` / Right Pin 7) | Purple | Hold `2s` AP ON, `5s` Hotspot reset, `10s` full Wi-Fi reset (built-in `FLASH`/`D3` works too!) |
| `D6` (`GPIO12`) | **Right Pin 9** | Relay 2 Restart `IN2` (`Ch 2`, same Active-LOW type) | Amber | Shares `3V` (R-Pin 6), `G` (R-Pin 7), mutex & `2s` cooldown with `D2`; `COM`/`NO` → motherboard `RESET_SW` |
| `D7` (`GPIO13`) | **Right Pin 10** | **PC817 Pin 4 (`C`)** — UPS Digital Input (`10s` outage / `2s` low-batt, `±500ms`) | Sky Blue | Internal `INPUT_PULLUP`, active-LOW (no code change needed). Optional external `4.7–10kΩ` pull-up to `3V` for noisy UPS environments. |
| `G` (`GND`) | **Right Pin 14** | **PC817 Pin 3 (`E`)** — Optocoupler Emitter | Black | **NodeMCU side only** — keep **separate** from UPS GND for full galvanic isolation! |
| **PC817 Pins 1 (`A`) & 2 (`K`)** | 4-Pin DIP | UPS Signal `+` via series resistor `R` (`A`) & **UPS GND (`-`)** (`K`) | Amber / Slate | `R` (`~4–6 mA`): `3.3V→330–470Ω`, `5V→680Ω–1kΩ`, `12V→1.8–2.2kΩ`, `24V→4.7kΩ`. AC signals need `1N4148` or `PC814`. |
| Ch 1 Relay `COM` / `NO` | Screw Terminal | Motherboard `PWR_SW` Pins 1 & 2 | Teal | Parallel with case power button — dry contact only (**NO AC!**) |
| Ch 2 Relay `COM` / `NO` | Screw Terminal | Motherboard `RESET_SW` Pins 1 & 2 | Teal | Parallel with case reset button — dry contact only (**NO AC!**) |
| Relay `NC` (both) | Screw Terminal | *Not Connected* | — | Leave empty |

> **PC817 Optocoupler Note:** Standard low-side wiring (**Pin 4 Collector → `D7`**, **Pin 3 Emitter → NodeMCU `G`**) works directly with `UPS_INPUT_ACTIVE_HIGH = false` and `INPUT_PULLUP` — **no firmware change required**. Never tie UPS `GND` to NodeMCU `G`. High-side wiring or inverted UPS signals require changing `UPS_INPUT_ACTIVE_HIGH = true` in [`pc_power_control/config.h`](pc_power_control/config.h).
>
> **Exact `HW-625` orientation:** Hold the NodeMCU upright with the **Wi-Fi antenna at the TOP** and the **Micro-USB port at the BOTTOM**, and count pins from top to bottom (1–15 per side). See [`docs/wiring-diagram.svg`](docs/wiring-diagram.svg) for the editable vector source.
>
> **LDR Polarity:** With the LDR connected to `3V` (**Left Pin 11**) and the **`10 kΩ`** resistor connected to `G` (**Left Pin 2**), brighter LED light produces a *higher* `A0` reading (default `ON >= 100`, `OFF <= 50`; editable live in **Config Controller** and persisted in EEPROM). Shield the LDR from room light with black tape or heat-shrink. If you reverse the divider (resistor on `3V`, LDR on `G`), set `LDR_INVERTED = true` in [`pc_power_control/config.h`](pc_power_control/config.h).

---

## Configuration (`secrets.h`)
1. Copy the template:
   ```bash
   cp pc_power_control/secrets.example.h pc_power_control/secrets.h
   ```
2. Edit `pc_power_control/secrets.h`:
   - `WIFI_SSID` / `WIFI_PASSWORD` — must be **2.4 GHz** Wi-Fi (match exact spaces/trailing spaces!). Factory default; can be updated anytime via the app's **Config NodeMCU** screen.
   - `AP_DEFAULT_SSID` / `AP_DEFAULT_PASSWORD` — factory default setup hotspot (`WPA2-PSK`, min `8` chars). Used for initial access and when resetting a forgotten hotspot password.
   - `MQTT_HOST` — VPS MQTT domain (`mqtt.<your-domain>`) or LAN IP (`192.168.x.x`).
   - `MQTT_PORT` — **`8883`** for MQTTS (default).
   - `MQTT_USERNAME` / `MQTT_PASSWORD` — must match Mosquitto `passwd` file.
   - `MQTT_APP_KEY_HEX` & `MQTT_KEY_ID` — must match `Backend/.env` exactly.
   - `MQTT_CA_CERT` — paste the contents of `Backend/mosquitto/certs/ca.crt` (generated with `Backend/scripts/gen-mqtt-certs.sh <YOUR_PC_LAN_IP>`).

> **Keep `secrets.h` out of Git** (already listed in `.gitignore`).

---

## Terminal Build, Auto-Library Install & Upload (PlatformIO)

### 1. Install PlatformIO CLI (one-time)
If you don't already have `pio` installed:
```bash
python3 -m venv ~/.local/pio-venv
~/.local/pio-venv/bin/pip install --upgrade platformio
```
*(Optional: add `alias pio="$HOME/.local/pio-venv/bin/pio"` to `~/.bashrc` or `~/.zshrc`.)*

### 2. Grant USB Serial Permission (one-time, avoids `sudo`)
```bash
sudo usermod -aG dialout $USER
```
Log out and back in (or reboot) once for the group change to take effect.

### 3. Build Only (auto-downloads ESP8266 toolchain & libraries)
PlatformIO automatically downloads `espressif8266`, `bertmelis/espMqttClient`, and `bblanchon/ArduinoJson` from `platformio.ini` on first run:
```bash
cd /home/sakib/VaultDrive/PC-Power-Control/NodeMCU
~/.local/pio-venv/bin/pio pkg install   # Optional explicit pre-download
~/.local/pio-venv/bin/pio run
```

### 4. Upload to NodeMCU Board
Check the connected USB port first:
```bash
ls -l /dev/ttyUSB* /dev/ttyACM*
```
Upload firmware (auto-installs missing libraries if needed):
```bash
cd /home/sakib/VaultDrive/PC-Power-Control/NodeMCU
~/.local/pio-venv/bin/pio run -t upload --upload-port /dev/ttyUSB0
```
*(If you haven't logged out/in after adding `dialout`, prefix the command with `sudo`.)*

### 5. Open Serial Monitor
```bash
~/.local/pio-venv/bin/pio device monitor -p /dev/ttyUSB0 -b 115200
```
Or **Upload + Monitor** in one command:
```bash
cd /home/sakib/VaultDrive/PC-Power-Control/NodeMCU && \
  ~/.local/pio-venv/bin/pio run -t upload --upload-port /dev/ttyUSB0 && \
  ~/.local/pio-venv/bin/pio device monitor -p /dev/ttyUSB0 -b 115200
```
Press **`Ctrl+C`** to exit the Serial Monitor (always close it before re-uploading).

### Expected Boot Log
```text
=== PC Power Control NodeMCU (ESP8266) ===
[SYS] Device=pc-01 BootId=... CPU=160MHz TLS=ON(MQTTS) RelayPin=5 ActiveHigh=1
[WIFI] Connecting to ...
[WIFI] Connected! IP=192.168.x.x RSSI=-49 dBm
[NTP] Sync requested...
[NTP] Waiting for clock sync before MQTTS handshake...
[MQTT] Connecting to mqtt.<your-domain>:8883...
[MQTT] Connected (sessionPresent=...)
[MQTT] Subscribing pc/pc-01/cmd QoS 2 (pid=1)
```

---

## Troubleshooting
| Symptom | Fix |
|---|---|
| Forgot Hotspot password | Hold onboard **`FLASH` (`D3`)** or **`D5` ↔ `G`** push switch for **`5s`** to reset Hotspot to `AP_DEFAULT_SSID`/`AP_DEFAULT_PASSWORD`, OR tap **Reset Password** remotely from the logged-in Android Dashboard while NodeMCU is online. |
| Left a jumper on `D5`–`G` at boot | Ignored safely until released once — press/short momentarily after boot to trigger `2s`/`5s`/`10s` holds. |
| `Permission denied: '/dev/ttyUSB0'` | Run `sudo usermod -aG dialout $USER` and re-login, or prefix upload/monitor with `sudo`. |
| Stuck on `[WIFI] Connecting to ...` | Confirm 2.4 GHz band and verify exact SSID characters including hidden/trailing spaces (`nmcli -t -f ACTIVE,SSID dev wifi`). |
| Stuck on `[NTP] Waiting for clock sync...` | BearSSL requires valid UTC time to verify X.509 certificates. Ensure router allows outbound UDP port `123` (NTP). |
| `[MQTT] Disconnected (TCP_DISCONNECTED, code=7)` | Verify `MQTT_HOST` matches the broker's current LAN IP (`hostname -I`), check Mosquitto is running (`docker ps`), and allow firewall port (`sudo ufw allow 8883/tcp`). |
| MQTTS cert verification fails after IP change | Regenerate certs with the new IP: `cd ../Backend && ./scripts/gen-mqtt-certs.sh <NEW_IP>`, paste the new `ca.crt` into `secrets.h`, restart Mosquitto, and re-upload. |
| `MPU` / `Relay` triggers at wrong logic | If your relay turns ON when pin is `LOW`, set `RELAY_ACTIVE_HIGH = false` in `config.h`. |

## Optional: Arduino IDE Setup
1. Install **ESP8266 Board Support** (3.x) in Boards Manager.
2. Select **NodeMCU 1.0 (ESP-12E Module)** and set **CPU Frequency: `160 MHz`**.
3. Install **espMqttClient** (`1.7.x`) and **ArduinoJson** (`7.x`) via Library Manager.
4. Open `pc_power_control/pc_power_control.ino` (`USE_MQTT_TLS` defaults to `1` in `config.h`) and click **Upload**.
