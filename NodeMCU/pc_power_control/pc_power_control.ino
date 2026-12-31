#include <Arduino.h>
#include <ArduinoJson.h>
#include <EEPROM.h>
#include <ESP8266WiFi.h>
#include <espMqttClient.h>
#include <time.h>

#include "config.h"
#include "secrets.h"
#include "crypto_envelope.h"
#include "replay_guard.h"
#include "wifi_config_portal.h"

// =============================================================================
// Global MQTT Client (TLS optional; AES-256-GCM payload encryption ALWAYS ON)
// =============================================================================
#if USE_MQTT_TLS
espMqttClientSecure g_mqtt;
#if !MQTT_TLS_INSECURE
BearSSL::X509List g_trustAnchors(MQTT_CA_CERT);
#endif
#else
espMqttClient g_mqtt;
#endif

// =============================================================================
// Persistent Global Buffers (espMqttClient keeps raw pointers for setWill!)
// =============================================================================
char g_topicStatus[64];
char g_topicTelemetry[64];
char g_topicAck[64];
char g_topicCmd[64];
char g_willEnvelope[320];

char g_bootId[20];
CryptoEnvelope::AesGcmCodec g_codec;
ReplayGuard g_replayGuard;
WifiConfigPortal g_portal;

// Static scratch buffers (keeps ESP8266 4 KB continuation stack virtually empty).
char g_txPlain[384];
char g_txAad[64];
char g_txEnvelope[MAX_MQTT_PAYLOAD_LEN];
char g_rxPlain[320];
char g_rxAad[64];

// Deferred callback flags (process MQTT subscribe/publish/crypto safely in loop() cont context).
volatile bool g_mqttJustConnected = false;
volatile bool g_pendingCmdReady = false;
size_t g_pendingCmdLen = 0;

// Chunked incoming MQTT reassembly buffer
char g_rxTopic[64];
char g_rxBuf[MAX_MQTT_PAYLOAD_LEN + 1];
size_t g_rxExpectedTotal = 0;
bool g_rxOverflow = false;

// =============================================================================
// Non-blocking Relay State Machine
// =============================================================================
bool g_relayActive = false;
uint32_t g_relayOffAt = 0;
uint32_t g_cooldownUntil = 0;
bool g_hasActiveCooldown = false;
char g_activeCmdId[48]{};
char g_activeAction[20]{};

// =============================================================================
// LDR Sensor State (Oversampled + Hysteresis + Debounced)
// =============================================================================
enum class PcState : uint8_t { UNKNOWN, OFF, ON };
PcState g_pcState = PcState::UNKNOWN;
PcState g_candidateState = PcState::UNKNOWN;
uint32_t g_candidateSince = 0;
int g_lastLdrRaw = -1;
int g_smoothedLdrRaw = -1;
int g_lastReportedLdrRaw = -1;
int g_ldrOnThreshold = LDR_ON_THRESHOLD;
int g_ldrOffThreshold = LDR_OFF_THRESHOLD;
bool g_telemetryDirty = true;
bool g_stateChangeTelemetry = true;
uint32_t g_telemetryRetryAfter = 0;

// =============================================================================
// Connectivity Timers
// =============================================================================
bool g_wifiConnecting = false;
bool g_mqttConnecting = false;
bool g_ntpConfigured = false;
uint32_t g_lastWifiAttempt = 0;
uint32_t g_lastMqttAttempt = 0;
uint32_t g_lastLdrSample = 0;
uint32_t g_lastTelemetrySent = 0;
uint32_t g_lastNtpLog = 0;

// Rollover-safe 64-bit uptime accumulator (handles 49.7-day uint32_t millis() wrap cleanly).
uint32_t g_lastUptimeMillis = 0;
uint64_t g_totalUptimeMs = 0;

// UPS digital-input pulse decoder & local safe auto-shutdown state (works even offline).
bool g_upsRawLast = false;
bool g_upsStableActive = false;
bool g_upsWaitForIdle = false;
uint32_t g_upsDebounceAt = 0;
uint32_t g_upsPulseStartedAt = 0;
bool g_hasOutageCooldown = false;
bool g_hasLowBattCooldown = false;
uint32_t g_lastOutageEventAt = 0;
uint32_t g_lastLowBattEventAt = 0;
char g_pendingUpsEvent[20]{};
uint32_t g_pendingUpsPulseMs = 0;
uint32_t g_pendingUpsQueuedAt = 0;
bool g_autoShutdownPending = false;
uint32_t g_autoShutdownAt = 0;
bool g_autoShutdownEnabled = USE_UPS_AUTO_SHUTDOWN;

// Periodic onboard LED heartbeat state (OFF 60s -> ON 5s -> repeat) + non-blocking blink feedback
bool g_statusLedOn = false;
uint32_t g_nextStatusLedToggle = 0;
uint8_t g_blinkTogglesRemaining = 0;
uint16_t g_blinkIntervalMs = 80;
uint32_t g_nextBlinkAt = 0;

// Wrap-safe millis comparison helper (safe across 49.7-day rollover).
static inline bool timeReached(uint32_t now, uint32_t target) {
  return static_cast<int32_t>(now - target) >= 0;
}

static inline uint64_t getUptimeSec(uint32_t now) {
  g_totalUptimeMs += static_cast<uint32_t>(now - g_lastUptimeMillis);
  g_lastUptimeMillis = now;
  return g_totalUptimeMs / 1000ULL;
}

static inline void writeRelayOutput(bool active) {
  uint8_t level = (RELAY_ACTIVE_HIGH ? (active ? HIGH : LOW) : (active ? LOW : HIGH));
  digitalWrite(RELAY_PIN, level);
}

static inline void writeRestartRelayOutput(bool active) {
  uint8_t level = (RESTART_RELAY_ACTIVE_HIGH ? (active ? HIGH : LOW) : (active ? LOW : HIGH));
  digitalWrite(RESTART_RELAY_PIN, level);
}

static inline bool readUpsInputActive() {
  bool high = (digitalRead(UPS_INPUT_PIN) == HIGH);
  return UPS_INPUT_ACTIVE_HIGH ? high : !high;
}

// =============================================================================
// EEPROM-Backed LDR Threshold Persistence (reads locally without server sync)
// =============================================================================
struct LdrEepromConfig {
  uint32_t magic;
  uint16_t version;
  int16_t onThreshold;
  int16_t offThreshold;
  uint32_t checksum;
};

static uint32_t computeLdrChecksum(const LdrEepromConfig& cfg) {
  uint32_t hash = 2166136261UL;
  const uint32_t fields[4] = {
      cfg.magic,
      static_cast<uint32_t>(cfg.version),
      static_cast<uint32_t>(static_cast<uint16_t>(cfg.onThreshold)),
      static_cast<uint32_t>(static_cast<uint16_t>(cfg.offThreshold)),
  };
  for (uint8_t i = 0; i < 4; ++i) {
    hash ^= fields[i];
    hash *= 16777619UL;
  }
  return hash;
}

static inline bool areValidLdrThresholds(int onVal, int offVal) {
  return (offVal >= 0) && (onVal <= 1023) && (offVal < onVal);
}

static void loadLdrConfigFromEeprom() {
  g_ldrOnThreshold = LDR_ON_THRESHOLD;
  g_ldrOffThreshold = LDR_OFF_THRESHOLD;

  EEPROM.begin(LDR_EEPROM_SIZE);
  LdrEepromConfig cfg{};
  EEPROM.get(0, cfg);
  EEPROM.end();

  if (cfg.magic == LDR_EEPROM_MAGIC &&
      cfg.version == LDR_EEPROM_VERSION &&
      cfg.checksum == computeLdrChecksum(cfg) &&
      areValidLdrThresholds(cfg.onThreshold, cfg.offThreshold)) {
    g_ldrOnThreshold = cfg.onThreshold;
    g_ldrOffThreshold = cfg.offThreshold;
    Serial.printf("[LDR] Loaded EEPROM thresholds: ON>=%d OFF<=%d\n",
                  g_ldrOnThreshold, g_ldrOffThreshold);
  } else {
    Serial.printf("[LDR] Using default thresholds: ON>=%d OFF<=%d\n",
                  g_ldrOnThreshold, g_ldrOffThreshold);
  }
}

static bool saveLdrConfigToEeprom(int onVal, int offVal) {
  if (!areValidLdrThresholds(onVal, offVal)) return false;

  LdrEepromConfig cfg{};
  cfg.magic = LDR_EEPROM_MAGIC;
  cfg.version = LDR_EEPROM_VERSION;
  cfg.onThreshold = static_cast<int16_t>(onVal);
  cfg.offThreshold = static_cast<int16_t>(offVal);
  cfg.checksum = computeLdrChecksum(cfg);

  EEPROM.begin(LDR_EEPROM_SIZE);
  EEPROM.put(0, cfg);
  bool ok = EEPROM.commit();
  EEPROM.end();

  if (!ok) {
    Serial.println("[LDR] EEPROM commit failed!");
    return false;
  }

  g_ldrOnThreshold = onVal;
  g_ldrOffThreshold = offVal;
  g_candidateState = g_pcState;
  g_lastReportedLdrRaw = -1;
  g_telemetryDirty = true;
  g_stateChangeTelemetry = true;
  Serial.printf("[LDR] Saved EEPROM thresholds: ON>=%d OFF<=%d\n",
                g_ldrOnThreshold, g_ldrOffThreshold);
  return true;
}

static void resetLdrConfigToDefault() {
  LdrEepromConfig empty{};
  EEPROM.begin(LDR_EEPROM_SIZE);
  EEPROM.put(0, empty);
  EEPROM.commit();
  EEPROM.end();

  g_ldrOnThreshold = LDR_ON_THRESHOLD;
  g_ldrOffThreshold = LDR_OFF_THRESHOLD;
  g_candidateState = g_pcState;
  g_lastReportedLdrRaw = -1;
  g_telemetryDirty = true;
  g_stateChangeTelemetry = true;
  Serial.printf("[LDR] Cleared EEPROM; restored defaults: ON>=%d OFF<=%d\n",
                g_ldrOnThreshold, g_ldrOffThreshold);
}

static int getLdrRawCb() { return g_lastLdrRaw; }
static int getLdrOnCb() { return g_ldrOnThreshold; }
static int getLdrOffCb() { return g_ldrOffThreshold; }

static void loadUpsConfig() {
  g_autoShutdownEnabled = USE_UPS_AUTO_SHUTDOWN;
  if (!LittleFS.exists(UPS_CONFIG_PATH)) return;
  File f = LittleFS.open(UPS_CONFIG_PATH, "r");
  if (!f) return;
  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, f);
  f.close();
  if (!err && doc["autoShutdown"].is<bool>()) {
    g_autoShutdownEnabled = doc["autoShutdown"].as<bool>();
  }
  Serial.printf("[UPS] Config loaded: autoShutdown=%d\n", g_autoShutdownEnabled ? 1 : 0);
}

static void saveUpsConfig() {
  File f = LittleFS.open(UPS_CONFIG_PATH, "w");
  if (!f) {
    Serial.println("[UPS] Failed to persist ups_config.json");
    return;
  }
  JsonDocument doc;
  doc["autoShutdown"] = g_autoShutdownEnabled;
  serializeJson(doc, f);
  f.close();
}

static void queueUpsEvent(const char* eventName, uint32_t pulseMs, uint32_t now) {
  strncpy(g_pendingUpsEvent, eventName, sizeof(g_pendingUpsEvent) - 1);
  g_pendingUpsEvent[sizeof(g_pendingUpsEvent) - 1] = '\0';
  g_pendingUpsPulseMs = pulseMs;
  g_pendingUpsQueuedAt = now;
  g_telemetryDirty = true;
  g_stateChangeTelemetry = true;
}

static uint32_t getAutoShutdownRemainingSec(uint32_t now) {
  if (!g_autoShutdownPending) return 0;
  if (timeReached(now, g_autoShutdownAt)) return 0;
  return (static_cast<uint32_t>(g_autoShutdownAt - now) + 999UL) / 1000UL;
}

// Debounced pulse-width decoder on D7 (GPIO13, 3.3V-safe):
//   - 10s +- 500ms -> POWER_OUTAGE
//   -  2s +- 500ms -> BATTERY_LOW (+ arms 2-min graceful auto-shutdown if PC is ON)
static void handleUpsInput(uint32_t now) {
  // Drop stale queued event if offline longer than cooldown window.
  if (g_pendingUpsEvent[0] != '\0' && timeReached(now, g_pendingUpsQueuedAt + UPS_EVENT_COOLDOWN_MS)) {
    g_pendingUpsEvent[0] = '\0';
    g_pendingUpsPulseMs = 0;
  }

  bool rawActive = readUpsInputActive();
  if (rawActive != g_upsRawLast) {
    g_upsRawLast = rawActive;
    g_upsDebounceAt = now;
  }
  if (!timeReached(now, g_upsDebounceAt + UPS_DEBOUNCE_MS)) {
    return;
  }

  // Boot-safe guard: ignore shorted/held pin at power-on until it returns idle once.
  if (g_upsWaitForIdle) {
    if (!rawActive) {
      g_upsWaitForIdle = false;
      g_upsStableActive = false;
    }
    return;
  }

  if (rawActive == g_upsStableActive) {
    return;
  }

  g_upsStableActive = rawActive;

  if (g_upsStableActive) {
    g_upsPulseStartedAt = g_upsDebounceAt;
    Serial.println("[UPS] Input pulse started.");
    return;
  }

  uint32_t pulseMs = g_upsDebounceAt - g_upsPulseStartedAt;
  Serial.printf("[UPS] Input pulse ended (duration=%u ms)\n", pulseMs);

  const bool isOutage =
      (pulseMs >= (UPS_OUTAGE_PULSE_MS - UPS_PULSE_TOLERANCE_MS)) &&
      (pulseMs <= (UPS_OUTAGE_PULSE_MS + UPS_PULSE_TOLERANCE_MS));
  const bool isLowBatt =
      (pulseMs >= (UPS_LOW_BATT_PULSE_MS - UPS_PULSE_TOLERANCE_MS)) &&
      (pulseMs <= (UPS_LOW_BATT_PULSE_MS + UPS_PULSE_TOLERANCE_MS));

  if (isOutage) {
    if (!g_hasOutageCooldown || timeReached(now, g_lastOutageEventAt + UPS_EVENT_COOLDOWN_MS)) {
      g_lastOutageEventAt = now;
      g_hasOutageCooldown = true;
      queueUpsEvent("POWER_OUTAGE", pulseMs, now);
      queueLedBlink(3, 120);
      Serial.printf("[UPS] POWER_OUTAGE detected (%u ms)\n", pulseMs);
    } else {
      Serial.println("[UPS] POWER_OUTAGE suppressed (cooldown active).");
    }
  } else if (isLowBatt) {
    if (!g_hasLowBattCooldown || timeReached(now, g_lastLowBattEventAt + UPS_EVENT_COOLDOWN_MS)) {
      g_lastLowBattEventAt = now;
      g_hasLowBattCooldown = true;
      queueUpsEvent("BATTERY_LOW", pulseMs, now);
      queueLedBlink(6, 70);
      Serial.printf("[UPS] BATTERY_LOW detected (%u ms)\n", pulseMs);
      if (g_autoShutdownEnabled && g_pcState == PcState::ON) {
        g_autoShutdownPending = true;
        g_autoShutdownAt = now + UPS_LOW_BATT_AUTO_SHUTDOWN_MS;
        Serial.printf("[UPS] Safe auto-shutdown scheduled in %us\n",
                      static_cast<unsigned>(UPS_LOW_BATT_AUTO_SHUTDOWN_MS / 1000UL));
      } else if (g_autoShutdownEnabled) {
        Serial.println("[UPS] Auto-shutdown skipped (PC is not ON).");
      } else {
        Serial.println("[UPS] Auto-shutdown disabled by user setting.");
      }
    } else {
      Serial.println("[UPS] BATTERY_LOW suppressed (cooldown active).");
    }
  } else {
    Serial.printf("[UPS] Ignored out-of-range pulse (%u ms)\n", pulseMs);
  }
}

// Local graceful auto-shutdown after BATTERY_LOW (safe even if Wi-Fi/VPS is down).
static void updateAutoShutdown(uint32_t now) {
  if (!g_autoShutdownPending) return;

  if (!g_autoShutdownEnabled || g_pcState != PcState::ON) {
    g_autoShutdownPending = false;
    g_telemetryDirty = true;
    g_stateChangeTelemetry = true;
    Serial.println(!g_autoShutdownEnabled
                       ? "[UPS] Auto-shutdown cancelled (disabled by setting)."
                       : "[UPS] Auto-shutdown cancelled (PC is no longer ON).");
    return;
  }

  if (!timeReached(now, g_autoShutdownAt)) return;
  if (g_relayActive) return;
  if (g_hasActiveCooldown && !timeReached(now, g_cooldownUntil)) return;

  g_autoShutdownPending = false;
  g_activeCmdId[0] = '\0';
  strncpy(g_activeAction, "AUTO_SHUTDOWN", sizeof(g_activeAction) - 1);
  g_activeAction[sizeof(g_activeAction) - 1] = '\0';

  g_relayActive = true;
  g_relayOffAt = now + RELAY_DEFAULT_PULSE_MS;
  writeRelayOutput(true);
  queueUpsEvent("AUTO_SHUTDOWN", 0, now);
  queueLedBlink(4, 100);
  Serial.printf("[UPS] Safe auto-shutdown Power Pulse started (%u ms on GPIO%u)\n",
                RELAY_DEFAULT_PULSE_MS, RELAY_PIN);
}

static inline void setStatusLed(bool on) {
  if (!USE_STATUS_LED) return;
  g_statusLedOn = on;
  digitalWrite(STATUS_LED_PIN, on ? LOW : HIGH);  // Built-in LED on NodeMCU is active-LOW
}

static void queueLedBlink(uint8_t count, uint16_t ms) {
  if (!USE_STATUS_LED || count == 0) return;
  g_blinkTogglesRemaining = static_cast<uint8_t>(count * 2);
  g_blinkIntervalMs = ms;
  g_nextBlinkAt = millis();
}

static void updateStatusLedHeartbeat(uint32_t now) {
  if (!USE_STATUS_LED) return;

  if (g_blinkTogglesRemaining > 0) {
    if (!timeReached(now, g_nextBlinkAt)) return;
    g_blinkTogglesRemaining--;
    setStatusLed(!g_statusLedOn);
    g_nextBlinkAt = now + g_blinkIntervalMs;
    if (g_blinkTogglesRemaining == 0) {
      setStatusLed(false);
      g_nextStatusLedToggle = now + STATUS_LED_OFF_INTERVAL_MS;
    }
    return;
  }

  if (!timeReached(now, g_nextStatusLedToggle)) return;

  if (g_statusLedOn) {
    setStatusLed(false);
    g_nextStatusLedToggle = now + STATUS_LED_OFF_INTERVAL_MS;
    Serial.println("[LED] Heartbeat OFF (next ON in 60s)");
  } else {
    setStatusLed(true);
    g_nextStatusLedToggle = now + STATUS_LED_ON_DURATION_MS;
    Serial.println("[LED] Heartbeat ON (5s)");
  }
}

static inline bool isNtpSynced() {
  return time(nullptr) >= static_cast<time_t>(NTP_VALID_EPOCH_MIN);
}

static const char* pcStateToStr(PcState state) {
  switch (state) {
    case PcState::ON: return "ON";
    case PcState::OFF: return "OFF";
    default: return "UNKNOWN";
  }
}

static void generateBootId() {
  uint8_t raw[8];
  uint32_t r1 = ESP.random();
  uint32_t r2 = ESP.random();
  memcpy(raw, &r1, 4);
  memcpy(raw + 4, &r2, 4);
  CryptoEnvelope::bytesToHex(raw, sizeof(raw), g_bootId);
}

static uint16_t publishEncryptedJson(const char* topic, const char* plainJson, uint8_t qos, bool retain) {
  if (!g_mqtt.connected() || !g_codec.isReady()) return 0;

  CryptoEnvelope::buildMqttAad("d2c", topic, g_txAad, sizeof(g_txAad));

  if (!g_codec.encryptToEnvelope(plainJson, g_txAad, g_txEnvelope, sizeof(g_txEnvelope))) {
    Serial.printf("[CRYPTO] Failed to encrypt message for %s (len=%u)\n",
                  topic, static_cast<unsigned>(strlen(plainJson)));
    return 0;
  }

  uint16_t pid = g_mqtt.publish(topic, qos, retain, g_txEnvelope);
  if (pid == 0) {
    Serial.printf("[MQTT] Publish failed for %s (len=%u heap=%u)\n",
                  topic, static_cast<unsigned>(strlen(g_txEnvelope)), ESP.getFreeHeap());
  }
  return pid;
}

static void prepareEncryptedLwt() {
  JsonDocument doc;
  doc["event"] = "offline";
  doc["deviceId"] = DEVICE_ID;
  doc["bootId"] = g_bootId;
  doc["reason"] = "lwt";

  serializeJson(doc, g_txPlain, sizeof(g_txPlain));

  CryptoEnvelope::buildMqttAad("d2c", g_topicStatus, g_txAad, sizeof(g_txAad));
  if (!g_codec.encryptToEnvelope(g_txPlain, g_txAad, g_willEnvelope, sizeof(g_willEnvelope))) {
    Serial.println("[FATAL] Could not encrypt LWT payload.");
    g_willEnvelope[0] = '\0';
    return;
  }

  // Note: espMqttClient retains raw pointers to g_topicStatus and g_willEnvelope.
  g_mqtt.setWill(g_topicStatus, MQTT_QOS_RELIABLE, true, g_willEnvelope);
}

static void publishOnlineStatus() {
  JsonDocument doc;
  doc["event"] = "online";
  doc["deviceId"] = DEVICE_ID;
  doc["bootId"] = g_bootId;
  doc["ntpSynced"] = isNtpSynced();
  doc["relayActive"] = g_relayActive;
  doc["ts"] = static_cast<int64_t>(time(nullptr));

  serializeJson(doc, g_txPlain, sizeof(g_txPlain));
  uint16_t pid = publishEncryptedJson(g_topicStatus, g_txPlain, MQTT_QOS_RELIABLE, true);
  Serial.printf("[MQTT] Online status pid=%u heap=%u\n", pid, ESP.getFreeHeap());
}

static void publishAck(const char* cmdId, const char* status, const char* message = nullptr) {
  JsonDocument doc;
  doc["cmdId"] = cmdId;
  doc["deviceId"] = DEVICE_ID;
  doc["bootId"] = g_bootId;
  doc["status"] = status;
  doc["ts"] = static_cast<int64_t>(time(nullptr));
  if (message && strlen(message) > 0) {
    doc["message"] = message;
  }

  serializeJson(doc, g_txPlain, sizeof(g_txPlain));
  publishEncryptedJson(g_topicAck, g_txPlain, MQTT_QOS_RELIABLE, false);
}

static void publishTelemetry() {
  JsonDocument doc;
  doc["deviceId"] = DEVICE_ID;
  doc["bootId"] = g_bootId;
  doc["pcState"] = pcStateToStr(g_pcState);
  doc["ldrRaw"] = g_lastLdrRaw >= 0 ? g_lastLdrRaw : 0;
  doc["ldrOnThreshold"] = g_ldrOnThreshold;
  doc["ldrOffThreshold"] = g_ldrOffThreshold;
  doc["relayActive"] = g_relayActive;
  doc["ntpSynced"] = isNtpSynced();
  doc["apActive"] = g_portal.isApActive();
  doc["apSec"] = g_portal.apRemainingSec(millis());
  doc["rssi"] = WiFi.RSSI();
  doc["uptimeSec"] = getUptimeSec(millis());
  doc["freeHeap"] = ESP.getFreeHeap();
  doc["autoShutdownEnabled"] = g_autoShutdownEnabled;
  doc["autoShutdownSec"] = getAutoShutdownRemainingSec(millis());
  if (g_pendingUpsEvent[0] != '\0') {
    doc["upsEvent"] = g_pendingUpsEvent;
    doc["upsPulseMs"] = g_pendingUpsPulseMs;
  }
  doc["ts"] = static_cast<int64_t>(time(nullptr));

  serializeJson(doc, g_txPlain, sizeof(g_txPlain));
  uint8_t qos = g_stateChangeTelemetry ? MQTT_QOS_RELIABLE : MQTT_QOS_HEARTBEAT;
  uint16_t pid = publishEncryptedJson(g_topicTelemetry, g_txPlain, qos, false);
  if (pid != 0) {
    g_lastReportedLdrRaw = g_lastLdrRaw;
    g_lastTelemetrySent = millis();
    g_telemetryDirty = false;
    g_stateChangeTelemetry = false;
    g_telemetryRetryAfter = 0;
    if (g_pendingUpsEvent[0] != '\0') {
      g_pendingUpsEvent[0] = '\0';
      g_pendingUpsPulseMs = 0;
    }
  } else {
    // Back off 1s before retrying if outbox/heap was temporarily tight (avoids serial spam).
    g_telemetryRetryAfter = millis() + 1000UL;
    g_lastTelemetrySent = millis();
    g_telemetryDirty = false;
  }
}

static int readLdrOversampled() {
  uint32_t sum = 0;
  for (uint8_t i = 0; i < LDR_SAMPLE_COUNT; ++i) {
    sum += static_cast<uint32_t>(analogRead(LDR_PIN));
    delayMicroseconds(250);
  }
  return static_cast<int>(sum / LDR_SAMPLE_COUNT);
}

static void updateLdrSensor(uint32_t now) {
  if (!timeReached(now, g_lastLdrSample + LDR_SAMPLE_INTERVAL_MS)) return;
  g_lastLdrSample = now;

  int instantRaw = readLdrOversampled();
  // Lightweight 50/50 EMA smoothing suppresses finger/50Hz AC spikes while keeping response crisp.
  if (g_smoothedLdrRaw < 0) {
    g_smoothedLdrRaw = instantRaw;
  } else {
    g_smoothedLdrRaw = (g_smoothedLdrRaw + instantRaw + 1) / 2;
  }
  int raw = g_smoothedLdrRaw;
  g_lastLdrRaw = raw;

  PcState instantState = g_pcState;
  if (!LDR_INVERTED) {
    if (raw >= g_ldrOnThreshold) {
      instantState = PcState::ON;
    } else if (raw <= g_ldrOffThreshold) {
      instantState = PcState::OFF;
    }
  } else {
    if (raw <= g_ldrOffThreshold) {
      instantState = PcState::ON;
    } else if (raw >= g_ldrOnThreshold) {
      instantState = PcState::OFF;
    }
  }

  // If still UNKNOWN on first boot, settle cleanly based on midpoint.
  if (g_pcState == PcState::UNKNOWN && instantState == PcState::UNKNOWN) {
    int midpoint = (g_ldrOnThreshold + g_ldrOffThreshold) / 2;
    bool aboveMid = raw >= midpoint;
    instantState = (!LDR_INVERTED ? aboveMid : !aboveMid) ? PcState::ON : PcState::OFF;
  }

  if (instantState != g_pcState) {
    if (instantState != g_candidateState) {
      g_candidateState = instantState;
      g_candidateSince = now;
    } else if (timeReached(now, g_candidateSince + LDR_DEBOUNCE_MS)) {
      g_pcState = instantState;
      g_telemetryDirty = true;
      g_stateChangeTelemetry = true;
      Serial.printf("[LDR] PC state -> %s (raw=%d)\n", pcStateToStr(g_pcState), raw);
    }
  } else {
    g_candidateState = g_pcState;
  }

  if (g_lastReportedLdrRaw < 0 || abs(raw - g_lastReportedLdrRaw) >= LDR_REPORT_DELTA) {
    g_telemetryDirty = true;
  }
}

static void updateRelayStateMachine(uint32_t now) {
  if (!g_relayActive) return;

  if (timeReached(now, g_relayOffAt)) {
  const bool isForceShutdown = (strcmp(g_activeAction, "FORCE_SHUTDOWN") == 0);
  const bool isRestart = (strcmp(g_activeAction, "RESTART") == 0);
  const bool isAutoShutdown = (strcmp(g_activeAction, "AUTO_SHUTDOWN") == 0);
    if (isRestart) {
      writeRestartRelayOutput(false);
    } else {
      writeRelayOutput(false);
    }
    g_relayActive = false;
    g_cooldownUntil = now + RELAY_COOLDOWN_MS;
    g_hasActiveCooldown = true;
    g_telemetryDirty = true;
    g_stateChangeTelemetry = true;
    Serial.printf("[RELAY] %s finished for %s (GPIO%u -> %s)\n",
                  isRestart ? "Restart pulse" : (isAutoShutdown ? "Auto shutdown" : (isForceShutdown ? "Force shutdown" : "Pulse")),
                  g_activeCmdId[0] ? g_activeCmdId : "local-ups",
                  isRestart ? RESTART_RELAY_PIN : RELAY_PIN,
                  (isRestart ? RESTART_RELAY_ACTIVE_HIGH : RELAY_ACTIVE_HIGH) ? "LOW" : "HIGH");

    if (strlen(g_activeCmdId) > 0) {
      publishAck(g_activeCmdId, "completed",
                 isRestart ? "Restart relay pulse completed."
                           : (isForceShutdown ? "Force shutdown pulse completed." : "Relay pulse completed."));
      g_activeCmdId[0] = '\0';
    }
    g_activeAction[0] = '\0';
  }
}

static void handleDecryptedCommand(const char* plainJson) {
  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, plainJson);
  if (err || !doc.is<JsonObject>()) {
    Serial.println("[CMD] Invalid JSON payload after decryption.");
    return;
  }

  const char* cmdId = doc["cmdId"] | "";
  const char* action = doc["action"] | "";
  const char* bootId = doc["bootId"] | "";
  const char* sessionId = doc["sessionId"] | "";
  uint32_t seq = doc["seq"] | 0U;
  int64_t cmdTsSec = doc["ts"].is<int64_t>() ? doc["ts"].as<int64_t>() : 0;
  int64_t ttlSec = doc["ttlSec"].is<int64_t>() ? doc["ttlSec"].as<int64_t>() : DEFAULT_CMD_TTL_SEC;
  const bool isPowerPulse = (strcmp(action, "POWER_PULSE") == 0);
  const bool isForceShutdown = (strcmp(action, "FORCE_SHUTDOWN") == 0);
  const bool isRestart = (strcmp(action, "RESTART") == 0);
  const bool isEnableAp = (strcmp(action, "ENABLE_AP") == 0);
  const bool isResetAp = (strcmp(action, "RESET_AP") == 0);
  const bool isDisableAp = (strcmp(action, "DISABLE_AP") == 0);
  const bool isSetAutoShutdown = (strcmp(action, "SET_AUTO_SHUTDOWN") == 0);
  const bool isSetLdrThresholds = (strcmp(action, "SET_LDR_THRESHOLDS") == 0);
  const bool isApAction = (isEnableAp || isResetAp || isDisableAp);
  uint32_t requestedMs = doc["durationMs"] |
      (isForceShutdown ? FORCE_SHUTDOWN_DEFAULT_MS : RELAY_DEFAULT_PULSE_MS);

  if (!isPowerPulse && !isForceShutdown && !isRestart && !isApAction && !isSetAutoShutdown && !isSetLdrThresholds) {
    if (strlen(cmdId) > 0) publishAck(cmdId, "rejected", "Unsupported action.");
    return;
  }

  ReplayGuard::CheckResult check = g_replayGuard.validate(
      cmdId,
      bootId,
      g_bootId,
      sessionId,
      seq,
      cmdTsSec,
      ttlSec,
      isNtpSynced(),
      static_cast<int64_t>(time(nullptr)));

  switch (check) {
    case ReplayGuard::CheckResult::OK:
      break;
    case ReplayGuard::CheckResult::DUPLICATE_CMD_ID:
      Serial.printf("[CMD] Duplicate ignored: %s\n", cmdId);
      publishAck(cmdId, "duplicate", "Command already executed.");
      return;
    case ReplayGuard::CheckResult::REPLAYED_SEQ:
      Serial.printf("[CMD] Replayed sequence rejected: %s (seq=%u)\n", cmdId, seq);
      publishAck(cmdId, "rejected", "Replayed sequence number.");
      return;
    case ReplayGuard::CheckResult::EXPIRED:
      Serial.printf("[CMD] Expired command rejected: %s\n", cmdId);
      publishAck(cmdId, "expired", "Command TTL expired.");
      return;
    case ReplayGuard::CheckResult::WRONG_BOOT_ID:
      Serial.printf("[CMD] Wrong bootId rejected: %s\n", cmdId);
      publishAck(cmdId, "rejected", "Stale bootId; device restarted.");
      return;
    default:
      publishAck(cmdId, "rejected", "Invalid command fields.");
      return;
  }

  uint32_t now = millis();

  // Remote auto-shutdown setting (never touches relay mutex or cooldown).
  if (isSetAutoShutdown) {
    if (!doc["enabled"].is<bool>()) {
      publishAck(cmdId, "rejected", "Missing boolean enabled field.");
      return;
    }
    g_replayGuard.record(cmdId, sessionId, seq);
    g_autoShutdownEnabled = doc["enabled"].as<bool>();
    saveUpsConfig();
    if (!g_autoShutdownEnabled && g_autoShutdownPending) {
      g_autoShutdownPending = false;
      Serial.println("[UPS] Pending auto-shutdown cancelled remotely.");
    }
    g_telemetryDirty = true;
    g_stateChangeTelemetry = true;
    Serial.printf("[UPS] Remote autoShutdown -> %s\n", g_autoShutdownEnabled ? "ON" : "OFF");
    publishAck(cmdId, "completed",
               g_autoShutdownEnabled ? "Low-battery auto-shutdown enabled."
                                     : "Low-battery auto-shutdown disabled.");
    return;
  }

  // Remote LDR threshold calibration saved directly to EEPROM (never touches relay mutex or cooldown).
  if (isSetLdrThresholds) {
    if (doc["reset"].is<bool>() && doc["reset"].as<bool>()) {
      g_replayGuard.record(cmdId, sessionId, seq);
      resetLdrConfigToDefault();
      publishAck(cmdId, "completed", "Light sensor thresholds reset to default.");
      return;
    }
    if (!doc["onThreshold"].is<int>() || !doc["offThreshold"].is<int>()) {
      publishAck(cmdId, "rejected", "Missing onThreshold/offThreshold integers.");
      return;
    }
    int onVal = doc["onThreshold"].as<int>();
    int offVal = doc["offThreshold"].as<int>();
    if (!areValidLdrThresholds(onVal, offVal)) {
      publishAck(cmdId, "rejected", "Invalid range: require 0 <= OFF < ON <= 1023.");
      return;
    }
    g_replayGuard.record(cmdId, sessionId, seq);
    if (!saveLdrConfigToEeprom(onVal, offVal)) {
      publishAck(cmdId, "failed", "Failed to save thresholds to EEPROM.");
      return;
    }
    publishAck(cmdId, "completed", "Light sensor thresholds saved to EEPROM.");
    return;
  }

  // Remote hotspot management commands (never touch the relay or cooldown!).
  if (isApAction) {
    g_replayGuard.record(cmdId, sessionId, seq);
    if (isEnableAp) {
      g_portal.enableAp(now, true);
      queueLedBlink(2, 90);
      publishAck(cmdId, "completed", "Hotspot enabled for 10 min.");
    } else if (isResetAp) {
      g_portal.resetApCredentials(now, true);
      queueLedBlink(5, 75);
      publishAck(cmdId, "completed", "Hotspot credentials reset to factory default.");
    } else {
      if (AP_ALWAYS_ON) {
        publishAck(cmdId, "rejected", "Hotspot is configured as always-on.");
      } else {
        g_portal.disableAp();
        publishAck(cmdId, "completed", "Hotspot turned off.");
      }
    }
    g_telemetryDirty = true;
    g_stateChangeTelemetry = true;
    return;
  }

  if (g_relayActive) {
    publishAck(cmdId, "busy", "Relay pulse already active.");
    return;
  }
  if (g_hasActiveCooldown && !timeReached(now, g_cooldownUntil)) {
    publishAck(cmdId, "busy", "Hardware cooldown active.");
    return;
  }

  // Clamp pulse strictly by action: 500..700 ms for normal pulse, 4000..8000 ms for force shutdown.
  uint32_t durationMs = requestedMs;
  if (isForceShutdown) {
    if (durationMs < FORCE_SHUTDOWN_MIN_MS) durationMs = FORCE_SHUTDOWN_MIN_MS;
    if (durationMs > FORCE_SHUTDOWN_MAX_MS) durationMs = FORCE_SHUTDOWN_MAX_MS;
  } else {
    if (durationMs < RELAY_MIN_PULSE_MS) durationMs = RELAY_MIN_PULSE_MS;
    if (durationMs > RELAY_MAX_PULSE_MS) durationMs = RELAY_MAX_PULSE_MS;
  }

  // Record command BEFORE activating relay so it can NEVER execute twice.
  g_replayGuard.record(cmdId, sessionId, seq);

  // Any manual Power/Force Shutdown/Restart cancels a pending local UPS auto-shutdown.
  if (g_autoShutdownPending) {
    g_autoShutdownPending = false;
    Serial.println("[UPS] Auto-shutdown cancelled (manual command received).");
  }

  strncpy(g_activeCmdId, cmdId, sizeof(g_activeCmdId) - 1);
  g_activeCmdId[sizeof(g_activeCmdId) - 1] = '\0';
  strncpy(g_activeAction, action, sizeof(g_activeAction) - 1);
  g_activeAction[sizeof(g_activeAction) - 1] = '\0';

  g_relayActive = true;
  g_relayOffAt = now + durationMs;
  if (isRestart) {
    writeRestartRelayOutput(true);
  } else {
    writeRelayOutput(true);
  }
  g_telemetryDirty = true;
  g_stateChangeTelemetry = true;

  Serial.printf("[RELAY] %s started for %s (%u ms, GPIO%u -> %s)\n",
                isRestart ? "Restart pulse" : (isForceShutdown ? "Force shutdown" : "Pulse"),
                g_activeCmdId, durationMs,
                isRestart ? RESTART_RELAY_PIN : RELAY_PIN,
                (isRestart ? RESTART_RELAY_ACTIVE_HIGH : RELAY_ACTIVE_HIGH) ? "HIGH" : "LOW");
  publishAck(g_activeCmdId, "started",
             isRestart ? "Restart relay energized."
                       : (isForceShutdown ? "Relay energized (force shutdown)." : "Relay energized."));
}

static void onMqttConnect(bool sessionPresent) {
  // Keep callback minimal; perform subscribe/crypto/publish safely in loop() cont context.
  g_mqttConnecting = false;
  g_mqttJustConnected = true;
  Serial.printf("[MQTT] Connected (sessionPresent=%d)\n", sessionPresent ? 1 : 0);
}

static void onMqttDisconnect(espMqttClientTypes::DisconnectReason reason) {
  g_mqttConnecting = false;
  g_mqttJustConnected = false;
  Serial.printf("[MQTT] Disconnected (%s, code=%u heap=%u)\n",
                espMqttClientTypes::disconnectReasonToString(reason),
                static_cast<unsigned>(reason),
                ESP.getFreeHeap());
  g_lastMqttAttempt = millis();
}

static void onMqttMessage(
    const espMqttClientTypes::MessageProperties& properties,
    const char* topic,
    const uint8_t* payload,
    size_t len,
    size_t index,
    size_t total) {
  // Never process retained commands (prevents stale power pulses after reboot).
  if (properties.retain) {
    return;
  }
  if (total == 0) return;

  if (index == 0) {
    strncpy(g_rxTopic, topic, sizeof(g_rxTopic) - 1);
    g_rxTopic[sizeof(g_rxTopic) - 1] = '\0';
    g_rxExpectedTotal = total;
    g_rxOverflow = (total > MAX_MQTT_PAYLOAD_LEN);
  }

  if (g_rxOverflow || index + len > MAX_MQTT_PAYLOAD_LEN) {
    g_rxOverflow = true;
    return;
  }

  memcpy(g_rxBuf + index, payload, len);
  if (index + len < total) return;

  g_rxBuf[total] = '\0';
  if (strcmp(g_rxTopic, g_topicCmd) != 0) return;

  g_pendingCmdLen = total;
  g_pendingCmdReady = true;
}

static void processPendingCommand() {
  if (!g_pendingCmdReady) return;
  size_t len = g_pendingCmdLen;
  g_pendingCmdReady = false;

  CryptoEnvelope::buildMqttAad("c2d", g_topicCmd, g_rxAad, sizeof(g_rxAad));
  if (!g_codec.decryptEnvelope(g_rxBuf, len, g_rxAad, g_rxPlain, sizeof(g_rxPlain))) {
    Serial.println("[CRYPTO] Rejected command: decryption or auth tag verification failed.");
    return;
  }

  handleDecryptedCommand(g_rxPlain);
  CryptoEnvelope::secureZero(g_rxPlain, sizeof(g_rxPlain));
}

static void ensureWifi(uint32_t now) {
  if (WiFi.status() == WL_CONNECTED) {
    g_wifiConnecting = false;
    if (!g_ntpConfigured) {
      Serial.printf("[WIFI] Connected! IP=%s RSSI=%d dBm\n",
                    WiFi.localIP().toString().c_str(), WiFi.RSSI());
      configTime(0, 0, "pool.ntp.org", "time.google.com", "time.cloudflare.com");
      g_ntpConfigured = true;
      Serial.println("[NTP] Sync requested...");
    }
    return;
  }

  if (g_wifiConnecting && !timeReached(now, g_lastWifiAttempt + WIFI_RECONNECT_INTERVAL_MS * 2)) {
    return;
  }

  if (timeReached(now, g_lastWifiAttempt + WIFI_RECONNECT_INTERVAL_MS)) {
    const NetConfig& netCfg = g_portal.config();
    if (strlen(netCfg.staSsid) == 0) return;
    g_lastWifiAttempt = now;
    g_wifiConnecting = true;
    Serial.printf("[WIFI] Connecting to %s...\n", netCfg.staSsid);
    WiFi.begin(netCfg.staSsid, netCfg.staPass);
  }
}

static void onStaConfigChanged() {
  Serial.printf("[WIFI] Reconnecting with updated SSID=\"%s\"\n", g_portal.config().staSsid);
  g_ntpConfigured = false;
  g_wifiConnecting = false;
  WiFi.disconnect(false);
  g_lastWifiAttempt = millis() - WIFI_RECONNECT_INTERVAL_MS;
}

static bool isMqttConnectedCb() {
  return g_mqtt.connected();
}

static void markTelemetryDirtyCb() {
  g_telemetryDirty = true;
  g_stateChangeTelemetry = true;
}

static void ensureMqtt(uint32_t now) {
  if (WiFi.status() != WL_CONNECTED) return;
  if (g_mqtt.connected()) {
    g_mqttConnecting = false;
    return;
  }

  if (g_mqttConnecting && !timeReached(now, g_lastMqttAttempt + 15000UL)) {
    return;
  }

#if USE_MQTT_TLS && !MQTT_TLS_INSECURE
  // BearSSL X.509 certificate validation requires valid NTP clock time.
  if (!isNtpSynced()) {
    if (timeReached(now, g_lastNtpLog + 5000UL)) {
      g_lastNtpLog = now;
      Serial.println("[NTP] Waiting for clock sync before MQTTS handshake...");
    }
    return;
  }
#endif

  if (timeReached(now, g_lastMqttAttempt + MQTT_RECONNECT_INTERVAL_MS)) {
    g_lastMqttAttempt = now;
    g_mqttConnecting = true;
    prepareEncryptedLwt();
    Serial.printf("[MQTT] Connecting to %s:%u...\n", MQTT_HOST, static_cast<unsigned>(MQTT_PORT));
    g_mqtt.connect();
  }
}

void setup() {
  // MUST run first: lock both relay pins in OFF state before anything else executes.
  writeRelayOutput(false);
  pinMode(RELAY_PIN, OUTPUT);
  writeRelayOutput(false);
  writeRestartRelayOutput(false);
  pinMode(RESTART_RELAY_PIN, OUTPUT);
  writeRestartRelayOutput(false);
  pinMode(UPS_INPUT_PIN, INPUT_PULLUP);
  g_upsRawLast = readUpsInputActive();
  g_upsStableActive = g_upsRawLast;
  g_upsWaitForIdle = g_upsStableActive;
  g_upsDebounceAt = millis();

  if (USE_STATUS_LED) {
    pinMode(STATUS_LED_PIN, OUTPUT);
    setStatusLed(false);
    g_nextStatusLedToggle = millis() + STATUS_LED_OFF_INTERVAL_MS;
  }

  Serial.begin(115200);
  delay(100);
  Serial.println("\n=== PC Power Control NodeMCU (ESP8266) ===");

  snprintf(g_topicStatus, sizeof(g_topicStatus), "%s/%s/status", TOPIC_PREFIX, DEVICE_ID);
  snprintf(g_topicTelemetry, sizeof(g_topicTelemetry), "%s/%s/telemetry", TOPIC_PREFIX, DEVICE_ID);
  snprintf(g_topicAck, sizeof(g_topicAck), "%s/%s/ack", TOPIC_PREFIX, DEVICE_ID);
  snprintf(g_topicCmd, sizeof(g_topicCmd), "%s/%s/cmd", TOPIC_PREFIX, DEVICE_ID);

  if (!g_codec.init(MQTT_APP_KEY_HEX, MQTT_KEY_ID)) {
    Serial.println("[FATAL] Invalid MQTT_APP_KEY_HEX (must be 64 hex chars). Halting.");
    while (true) {
      delay(1000);
    }
  }

  generateBootId();
  g_replayGuard.reset();
  Serial.printf("[SYS] Device=%s BootId=%s CPU=%uMHz TLS=%s PowerPin=%u RestartPin=%u UpsPin=%u ActiveHigh=%d\n",
                DEVICE_ID, g_bootId, ESP.getCpuFreqMHz(),
                USE_MQTT_TLS ? "ON(MQTTS)" : "OFF",
                RELAY_PIN, RESTART_RELAY_PIN, UPS_INPUT_PIN, RELAY_ACTIVE_HIGH ? 1 : 0);

  WiFi.setAutoReconnect(true);
  WiFi.persistent(false);
  WiFi.hostname(MQTT_CLIENT_ID);
  g_portal.setLdrCallbacks(getLdrRawCb, getLdrOnCb, getLdrOffCb, saveLdrConfigToEeprom, resetLdrConfigToDefault);
  g_portal.begin(isMqttConnectedCb, onStaConfigChanged, markTelemetryDirtyCb, queueLedBlink);
  loadLdrConfigFromEeprom();
  loadUpsConfig();

  g_mqtt.setServer(MQTT_HOST, MQTT_PORT);
  g_mqtt.setClientId(MQTT_CLIENT_ID);
  g_mqtt.setCredentials(MQTT_USERNAME, MQTT_PASSWORD);
  g_mqtt.setKeepAlive(MQTT_KEEPALIVE_SEC);
  g_mqtt.setCleanSession(false);
  g_mqtt.onConnect(onMqttConnect);
  g_mqtt.onDisconnect(onMqttDisconnect);
  g_mqtt.onMessage(onMqttMessage);

#if USE_MQTT_TLS
  // Sized for compact ECDSA P-256 certs + ~450 B encrypted envelopes while preserving ESP8266 heap.
  g_mqtt.setBufferSizes(2048, 1024);
#if MQTT_TLS_INSECURE
  g_mqtt.setInsecure();
  Serial.println("[WARN] MQTT TLS certificate verification disabled (lab mode).");
#else
  g_mqtt.setTrustAnchors(&g_trustAnchors);
  Serial.printf("[TLS] CA trust anchors=%u heap=%u\n",
                static_cast<unsigned>(g_trustAnchors.getCount()),
                ESP.getFreeHeap());
#endif
#endif

  g_lastUptimeMillis = millis();
  g_lastLdrSample = g_lastUptimeMillis - LDR_SAMPLE_INTERVAL_MS;
  g_lastWifiAttempt = g_lastUptimeMillis - WIFI_RECONNECT_INTERVAL_MS;
  g_lastMqttAttempt = g_lastUptimeMillis - MQTT_RECONNECT_INTERVAL_MS;
}

void loop() {
  uint32_t now = millis();
  getUptimeSec(now);

  // Always enforce relay pulse shutoff first, regardless of network state.
  updateRelayStateMachine(now);

  // Periodic onboard LED heartbeat: OFF 1 min -> ON 5 sec -> repeat.
  updateStatusLedHeartbeat(now);

  // Maintain Wi-Fi & MQTT connections non-blockingly.
  ensureWifi(now);
  g_portal.loop(now);
  ensureMqtt(now);
  g_mqtt.loop();

  // Handle post-connect subscribe + online status safely outside callback context.
  if (g_mqttJustConnected && g_mqtt.connected()) {
    g_mqttJustConnected = false;
    uint16_t subPid = g_mqtt.subscribe(g_topicCmd, MQTT_QOS_RELIABLE);
    Serial.printf("[MQTT] Subscribing %s QoS %u (pid=%u)\n", g_topicCmd, MQTT_QOS_RELIABLE, subPid);
    publishOnlineStatus();
    g_telemetryDirty = true;
    g_stateChangeTelemetry = true;
  }

  // Decrypt and execute any queued MQTT command safely in loop() cont context.
  processPendingCommand();

  // Sample LDR sensor & debounce PC power LED status.
  updateLdrSensor(now);

  // Decode UPS digital-input pulses (D7) & execute local safe auto-shutdown countdown if armed.
  handleUpsInput(now);
  updateAutoShutdown(now);

  // Send critical state changes immediately (QoS 2); rate-limit normal/delta telemetry to 1 Hz (QoS 1).
  if (g_mqtt.connected()) {
    bool retryReady = (g_telemetryRetryAfter == 0) || timeReached(now, g_telemetryRetryAfter);
    bool gapElapsed = timeReached(now, g_lastTelemetrySent + MIN_TELEMETRY_GAP_MS);
    bool periodicDue = timeReached(now, g_lastTelemetrySent + TELEMETRY_INTERVAL_MS);
    if (retryReady && (g_stateChangeTelemetry || ((g_telemetryDirty || periodicDue) && gapElapsed))) {
      publishTelemetry();
    }
  }
}
