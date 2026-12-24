#pragma once

#include <Arduino.h>

// =============================================================================
// Hardware Pin Configuration (NodeMCU v2 / v3 ESP8266)
// =============================================================================
// Safe boot pin: GPIO4 (D2, Right Pin 3 on HW-625) stays high-impedance at reset.
// (Switched from D1/GPIO5 to isolate stuck-HIGH issue on D1.)
// AVOID D0 (GPIO16), D3 (GPIO0), D4 (GPIO2), D8 (GPIO15) for relay control.
constexpr uint8_t RELAY_PIN = D2;  // GPIO4

// ESP8266 has a single 10-bit ADC pin: A0 (0..1023).
constexpr uint8_t LDR_PIN = A0;

// Active-LOW relay module (typical 5V SRD-05VDC-SL-C boards):
// idle = HIGH (relay OFF), active pulse = LOW for 500-700 ms (relay ON), then HIGH.
// If your relay board is active-HIGH, change this to true.
constexpr bool RELAY_ACTIVE_HIGH = false;

// Optional onboard status LED (built-in LED on NodeMCU is active-LOW on D4).
// Periodic heartbeat cycle: stays OFF for 1 minute, turns ON for 5 seconds, repeats.
constexpr bool USE_STATUS_LED = true;
constexpr uint8_t STATUS_LED_PIN = LED_BUILTIN;
constexpr uint32_t STATUS_LED_OFF_INTERVAL_MS = 60000UL;  // 1 minute OFF
constexpr uint32_t STATUS_LED_ON_DURATION_MS = 5000UL;    // 5 seconds ON

// =============================================================================
// Config Hotspot (Smart Auto-AP + On-Demand) & Hardware Reset Pins
// =============================================================================
// Built-in FLASH button (D3 / GPIO0, active-LOW after boot) AND dedicated external
// jumper/push-switch pin (D5 / GPIO14, Right Pin 8 next to G/Right Pin 7 on HW-625).
// Hold 2s -> Enable Hotspot (10 min), 5s -> Reset Hotspot creds, 10s -> Full Wi-Fi reset.
constexpr uint8_t FLASH_BUTTON_PIN = D3;        // GPIO0 (built-in FLASH button)
constexpr uint8_t AP_RESET_SWITCH_PIN = D5;     // GPIO14 (external push switch / jumper to G)
constexpr uint32_t AP_ENABLE_HOLD_MS = 2000UL;
constexpr uint32_t AP_RESET_HOLD_MS = 5000UL;
constexpr uint32_t FULL_WIFI_RESET_HOLD_MS = 10000UL;

// Recommended: false (Smart Auto-AP saves ESP8266 heap for MQTTS TLS & reduces exposure).
// Turns ON automatically when router Wi-Fi fails > AP_AUTO_ENABLE_AFTER_MS, or on demand.
constexpr bool AP_ALWAYS_ON = false;
constexpr uint32_t AP_AUTO_ENABLE_AFTER_MS = 15000UL;
constexpr uint32_t AP_ONDEMAND_TIMEOUT_MS = 10UL * 60UL * 1000UL;  // 10 minutes
constexpr uint8_t AP_MAX_CONNECTIONS = 1;
constexpr uint8_t AP_CHANNEL = 1;
constexpr uint16_t CONFIG_HTTP_PORT = 80;
constexpr const char* NET_CONFIG_PATH = "/net_config.json";

#ifndef AP_DEFAULT_SSID
#define AP_DEFAULT_SSID "PowerCtrl-Setup"
#endif
#ifndef AP_DEFAULT_PASSWORD
#define AP_DEFAULT_PASSWORD "ChangeSetupApPass!2026"
#endif

// =============================================================================
// Relay Pulse Safety & Timing
// =============================================================================
constexpr uint32_t RELAY_MIN_PULSE_MS = 500;
constexpr uint32_t RELAY_MAX_PULSE_MS = 700;
constexpr uint32_t RELAY_DEFAULT_PULSE_MS = 600;
constexpr uint32_t FORCE_SHUTDOWN_MIN_MS = 4000;
constexpr uint32_t FORCE_SHUTDOWN_MAX_MS = 8000;
constexpr uint32_t FORCE_SHUTDOWN_DEFAULT_MS = 6000;
constexpr uint32_t RELAY_COOLDOWN_MS = 2000;

// =============================================================================
// LDR Sensor Demo Range (Calibrate later based on your PC Power LED readings)
// =============================================================================
// Uses hysteresis + debounce so LED PWM flicker or brief flashes never toggle state.
constexpr int LDR_ON_THRESHOLD = 650;    // raw >= 650 -> PC ON  (when LDR_INVERTED == false)
constexpr int LDR_OFF_THRESHOLD = 450;   // raw <= 450 -> PC OFF (when LDR_INVERTED == false)
constexpr bool LDR_INVERTED = false;     // Set true if bright LED produces LOWER ADC value
constexpr uint8_t LDR_SAMPLE_COUNT = 8;  // Oversample count per reading
constexpr uint32_t LDR_SAMPLE_INTERVAL_MS = 1000;  // Sample A0 once per second (no jitter spam)
constexpr uint32_t LDR_DEBOUNCE_MS = 1500;         // Require 2 consecutive 1s readings to toggle PC state
constexpr int LDR_REPORT_DELTA = 80;               // Only flag extra report on meaningful light change (~8%)

// =============================================================================
// Telemetry, MQTT & Replay Protection
// =============================================================================
constexpr uint32_t TELEMETRY_INTERVAL_MS = 1000;     // 1s heartbeat enables ~3s offline detection
constexpr uint32_t MIN_TELEMETRY_GAP_MS = 1000;      // Rate-limit non-critical delta updates to 1 Hz
constexpr uint32_t WIFI_RECONNECT_INTERVAL_MS = 5000;
constexpr uint32_t MQTT_RECONNECT_INTERVAL_MS = 3000;
constexpr uint16_t MQTT_KEEPALIVE_SEC = 10;
constexpr uint8_t MQTT_QOS_RELIABLE = 2;   // QoS 2: commands, ACKs, status/LWT, state changes
constexpr uint8_t MQTT_QOS_HEARTBEAT = 1;  // QoS 1: periodic 1s telemetry (low broker overhead)

constexpr size_t MAX_MQTT_PAYLOAD_LEN = 640;
constexpr size_t MAX_CMD_ID_HISTORY = 32;
constexpr size_t MAX_SESSION_HISTORY = 8;
constexpr int64_t MAX_CLOCK_FUTURE_SKEW_SEC = 10;
constexpr int64_t DEFAULT_CMD_TTL_SEC = 15;
constexpr uint32_t NTP_VALID_EPOCH_MIN = 1700000000UL;

// Default to MQTTS (TLS 1.2+ on port 8883) with MQTT_CA_CERT in secrets.h.
// Application-layer AES-256-GCM encryption is ALWAYS enabled regardless of this flag.
#ifndef USE_MQTT_TLS
#define USE_MQTT_TLS 1
#endif

// If USE_MQTT_TLS == 1, set to 0 ONLY for quick lab testing with self-signed certs.
#ifndef MQTT_TLS_INSECURE
#define MQTT_TLS_INSECURE 0
#endif
