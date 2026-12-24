#pragma once

// Copy this file to "secrets.h" in the same folder and fill in your real values.
// Never commit secrets.h to version control.

// Wi-Fi credentials (factory default; can be updated from the Android app hotspot config)
#define WIFI_SSID "YOUR_WIFI_SSID"
#define WIFI_PASSWORD "YOUR_WIFI_PASSWORD"

// Setup Hotspot (SoftAP) factory defaults — WPA2-PSK password must be 8-63 chars.
// Reset anytime by holding onboard FLASH (D3) or D5-to-G switch for 5s, or remotely from app.
#define AP_DEFAULT_SSID "PowerCtrl-Setup"
#define AP_DEFAULT_PASSWORD "ChangeSetupApPass!2026"

// MQTT Broker settings (MQTTS over TLS 1.2+ on port 8883)
#define MQTT_HOST "mqtt.yourdomain.com"  // Or your broker LAN IP (e.g. 192.168.x.x)
#define MQTT_PORT 8883  // Use 1883 only if USE_MQTT_TLS is set to 0
#define MQTT_CLIENT_ID "nodemcu-pc-01"
#define MQTT_USERNAME "nodemcu-pc-01"
#define MQTT_PASSWORD "ChangeMqttDevicePass!2026"

// Topic namespace (must match Backend .env MQTT_TOPIC_PREFIX & MQTT_DEVICE_ID)
#define TOPIC_PREFIX "pc"
#define DEVICE_ID "pc-01"

// Application-layer AES-256-GCM key (64 hex chars = 32 bytes).
// MUST match Backend MQTT_APP_KEY_HEX and MQTT_KEY_ID exactly!
// Generate fresh keys using: cd Backend && npm run gen-keys
#define MQTT_KEY_ID "m1"
#define MQTT_APP_KEY_HEX "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

// Optional PEM CA certificate (used only when USE_MQTT_TLS == 1 and MQTT_TLS_INSECURE == 0).
#if USE_MQTT_TLS && !MQTT_TLS_INSECURE
static const char MQTT_CA_CERT[] PROGMEM = R"EOF(
-----BEGIN CERTIFICATE-----
REPLACE_WITH_YOUR_MQTT_BROKER_CA_CERTIFICATE
-----END CERTIFICATE-----
)EOF";
#endif
