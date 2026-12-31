#pragma once

#include <Arduino.h>
#include <ArduinoJson.h>
#include <ESP8266WebServer.h>
#include <ESP8266WiFi.h>
#include <LittleFS.h>
#include <string.h>

#include "config.h"
#include "secrets.h"

/**
 * Self-contained Wi-Fi & Hotspot provisioning manager for ESP8266:
 *  - Persists router Wi-Fi & custom SoftAP credentials in LittleFS (/net_config.json)
 *  - Smart Auto-AP + On-Demand SoftAP (conserves BearSSL MQTTS heap when AP is idle)
 *  - Minimal authenticated JSON HTTP API on 192.168.4.1 (X-Setup-Key == current AP password)
 *  - Dual physical reset triggers: onboard FLASH (D3/GPIO0) AND external switch/jumper (D5/GPIO14 <-> GND)
 *      Hold 2s  -> Enable Hotspot (10 min)
 *      Hold 5s  -> Reset Hotspot SSID/password to secrets.h defaults + Enable Hotspot
 *      Hold 10s -> Reset Hotspot + Router Wi-Fi to secrets.h defaults + Enable Hotspot
 */
struct NetConfig {
  char staSsid[33]{};
  char staPass[65]{};
  char apSsid[33]{};
  char apPass[65]{};
};

class WifiConfigPortal {
 public:
  void begin(bool (*isMqttConnectedFn)(), void (*onStaConfigChangedFn)(), void (*onStateDirtyFn)(),
             void (*blinkLedFn)(uint8_t count, uint16_t ms)) {
    isMqttConnectedFn_ = isMqttConnectedFn;
    onStaConfigChangedFn_ = onStaConfigChangedFn;
    onStateDirtyFn_ = onStateDirtyFn;
    blinkLedFn_ = blinkLedFn;

    pinMode(FLASH_BUTTON_PIN, INPUT_PULLUP);
    pinMode(AP_RESET_SWITCH_PIN, INPUT_PULLUP);
    // Ignore any button/jumper already shorted at power-on until it is released once.
    flashWaitRelease_ = (digitalRead(FLASH_BUTTON_PIN) == LOW);
    extWaitRelease_ = (digitalRead(AP_RESET_SWITCH_PIN) == LOW);

    fsReady_ = LittleFS.begin();
    if (!fsReady_) {
      Serial.println("[FS] LittleFS mount failed; formatting...");
      if (LittleFS.format() && LittleFS.begin()) {
        fsReady_ = true;
      }
    }
    loadConfig();
    registerRoutes();

    uint32_t now = millis();
    staLostSince_ = now;

    if (AP_ALWAYS_ON || strlen(cfg_.staSsid) == 0) {
      enableAp(now, false);
    } else {
      WiFi.mode(WIFI_STA);
    }
  }

  const NetConfig& config() const { return cfg_; }
  bool isApActive() const { return apActive_; }

  uint32_t apRemainingSec(uint32_t now) const {
    if (!apActive_) return 0;
    if (AP_ALWAYS_ON || staLostApReason_) return 0;
    int32_t diff = static_cast<int32_t>(apDisableAt_ - now);
    return diff > 0 ? static_cast<uint32_t>(diff / 1000L) : 0;
  }

  void enableAp(uint32_t now, bool onDemand = true) {
    bool wasActive = apActive_;
    if (onDemand && !AP_ALWAYS_ON) {
      apDisableAt_ = now + AP_ONDEMAND_TIMEOUT_MS;
      staLostApReason_ = false;
    }

    if (!wasActive) {
      WiFi.mode(WIFI_AP_STA);
      WiFi.softAPConfig(
          IPAddress(192, 168, 4, 1),
          IPAddress(192, 168, 4, 1),
          IPAddress(255, 255, 255, 0));
      bool ok = WiFi.softAP(cfg_.apSsid, cfg_.apPass, AP_CHANNEL, false, AP_MAX_CONNECTIONS);
      if (ok) {
        apActive_ = true;
        server_.begin();
        Serial.printf("[AP] Started SSID=\"%s\" IP=%s maxConn=%u heap=%u\n",
                      cfg_.apSsid, WiFi.softAPIP().toString().c_str(),
                      AP_MAX_CONNECTIONS, ESP.getFreeHeap());
        if (onStateDirtyFn_) onStateDirtyFn_();
      } else {
        Serial.println("[AP] Failed to start SoftAP.");
      }
    } else if (onDemand && !AP_ALWAYS_ON) {
      Serial.printf("[AP] Extended hotspot window (%lus remaining)\n",
                    static_cast<unsigned long>(apRemainingSec(now)));
    }
  }

  void disableAp() {
    if (!apActive_) return;
    server_.stop();
    WiFi.softAPdisconnect(true);
    WiFi.mode(WIFI_STA);
    apActive_ = false;
    staLostApReason_ = false;
    Serial.printf("[AP] Stopped (WIFI_STA only) heap=%u\n", ESP.getFreeHeap());
    if (onStateDirtyFn_) onStateDirtyFn_();
  }

  void resetApCredentials(uint32_t now, bool keepApOpen) {
    copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), AP_DEFAULT_SSID);
    copyStr(cfg_.apPass, sizeof(cfg_.apPass), AP_DEFAULT_PASSWORD);
    saveConfig();
    Serial.printf("[AP] Credentials reset to default SSID=\"%s\"\n", cfg_.apSsid);

    if (keepApOpen || AP_ALWAYS_ON || apActive_) {
      pendingApRestartAt_ = now + 500UL;
      pendingApEnable_ = true;
    }
    if (onStateDirtyFn_) onStateDirtyFn_();
  }

  void resetAllNetworkCredentials(uint32_t now) {
    copyStr(cfg_.staSsid, sizeof(cfg_.staSsid), WIFI_SSID);
    copyStr(cfg_.staPass, sizeof(cfg_.staPass), WIFI_PASSWORD);
    copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), AP_DEFAULT_SSID);
    copyStr(cfg_.apPass, sizeof(cfg_.apPass), AP_DEFAULT_PASSWORD);
    saveConfig();
    Serial.printf("[NET] Full reset -> STA=\"%s\" AP=\"%s\"\n", cfg_.staSsid, cfg_.apSsid);

    pendingStaReconnectAt_ = now + 400UL;
    pendingApRestartAt_ = now + 600UL;
    pendingApEnable_ = true;
    if (onStateDirtyFn_) onStateDirtyFn_();
  }

  void loop(uint32_t now) {
    if (apActive_) {
      server_.handleClient();
    }

    handleResetButton(now, FLASH_BUTTON_PIN, flashDown_, flashWaitRelease_,
                      flashPressedAt_, flashStage_, "FLASH/D3");
    handleResetButton(now, AP_RESET_SWITCH_PIN, extDown_, extWaitRelease_,
                      extPressedAt_, extStage_, "EXT/D5");

    // Apply deferred AP restart/off so HTTP responses finish flushing to the phone first.
    if (pendingApRestartAt_ != 0 && timeReached(now, pendingApRestartAt_)) {
      pendingApRestartAt_ = 0;
      bool enable = pendingApEnable_;
      pendingApEnable_ = false;
      if (apActive_) {
        server_.stop();
        WiFi.softAPdisconnect(true);
        apActive_ = false;
      }
      if (enable) {
        enableAp(now, true);
      } else {
        disableAp();
      }
    }

    if (pendingStaReconnectAt_ != 0 && timeReached(now, pendingStaReconnectAt_)) {
      pendingStaReconnectAt_ = 0;
      if (onStaConfigChangedFn_) {
        onStaConfigChangedFn_();
      }
    }

    // Smart Auto-AP: turn on if router stays disconnected; turn off after idle timeout when connected.
    if (!AP_ALWAYS_ON) {
      bool staUp = (WiFi.status() == WL_CONNECTED);
      if (staUp) {
        staLostSince_ = 0;
        if (staLostApReason_ && apActive_ && WiFi.softAPgetStationNum() == 0) {
          // Router recovered and no phone is connected -> close auto-fallback AP to free heap.
          disableAp();
        } else if (apActive_ && !staLostApReason_ && timeReached(now, apDisableAt_)) {
          if (WiFi.softAPgetStationNum() == 0) {
            disableAp();
          } else {
            // Keep AP alive while a phone is actively connected to configure it.
            apDisableAt_ = now + 60000UL;
          }
        }
      } else {
        if (staLostSince_ == 0) {
          staLostSince_ = now;
        }
        if (!apActive_ && timeReached(now, staLostSince_ + AP_AUTO_ENABLE_AFTER_MS)) {
          staLostApReason_ = true;
          enableAp(now, false);
        }
      }
    }
  }

  void setLdrCallbacks(
      int (*getLdrRawFn)(),
      int (*getLdrOnFn)(),
      int (*getLdrOffFn)(),
      bool (*setLdrFn)(int onVal, int offVal),
      void (*resetLdrFn)()) {
    getLdrRawFn_ = getLdrRawFn;
    getLdrOnFn_ = getLdrOnFn;
    getLdrOffFn_ = getLdrOffFn;
    setLdrFn_ = setLdrFn;
    resetLdrFn_ = resetLdrFn;
  }

 private:
  static inline bool timeReached(uint32_t now, uint32_t target) {
    return static_cast<int32_t>(now - target) >= 0;
  }

  static void copyStr(char* dst, size_t cap, const char* src) {
    if (!dst || cap == 0) return;
    if (!src) {
      dst[0] = '\0';
      return;
    }
    strncpy(dst, src, cap - 1);
    dst[cap - 1] = '\0';
  }

  static bool constantTimeEquals(const char* a, const char* b) {
    if (!a || !b) return false;
    size_t lenA = strlen(a);
    size_t lenB = strlen(b);
    size_t maxLen = lenA > lenB ? lenA : lenB;
    uint8_t diff = (lenA != lenB) ? 1 : 0;
    for (size_t i = 0; i < maxLen; ++i) {
      uint8_t ca = (i < lenA) ? static_cast<uint8_t>(a[i]) : 0;
      uint8_t cb = (i < lenB) ? static_cast<uint8_t>(b[i]) : 0;
      diff |= (ca ^ cb);
    }
    return diff == 0;
  }

  void setDefaults() {
    copyStr(cfg_.staSsid, sizeof(cfg_.staSsid), WIFI_SSID);
    copyStr(cfg_.staPass, sizeof(cfg_.staPass), WIFI_PASSWORD);
    copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), AP_DEFAULT_SSID);
    copyStr(cfg_.apPass, sizeof(cfg_.apPass), AP_DEFAULT_PASSWORD);
  }

  void loadConfig() {
    setDefaults();
    if (!fsReady_ || !LittleFS.exists(NET_CONFIG_PATH)) {
      saveConfig();
      return;
    }

    File f = LittleFS.open(NET_CONFIG_PATH, "r");
    if (!f) return;

    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err || !doc.is<JsonObject>()) {
      Serial.println("[FS] Corrupt net_config.json; restoring defaults.");
      saveConfig();
      return;
    }

    const char* staSsid = doc["staSsid"] | "";
    const char* staPass = doc["staPass"] | "";
    const char* apSsid = doc["apSsid"] | "";
    const char* apPass = doc["apPass"] | "";

    if (strlen(staSsid) <= 32 && strlen(staPass) <= 64) {
      copyStr(cfg_.staSsid, sizeof(cfg_.staSsid), staSsid);
      copyStr(cfg_.staPass, sizeof(cfg_.staPass), staPass);
    }
    if (strlen(apSsid) >= 1 && strlen(apSsid) <= 32 &&
        strlen(apPass) >= 8 && strlen(apPass) <= 63) {
      copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), apSsid);
      copyStr(cfg_.apPass, sizeof(cfg_.apPass), apPass);
    }
    Serial.printf("[FS] Loaded config STA=\"%s\" AP=\"%s\"\n", cfg_.staSsid, cfg_.apSsid);
  }

  bool saveConfig() {
    if (!fsReady_) return false;
    File f = LittleFS.open(NET_CONFIG_PATH, "w");
    if (!f) {
      Serial.println("[FS] Failed to write net_config.json");
      return false;
    }
    JsonDocument doc;
    doc["staSsid"] = cfg_.staSsid;
    doc["staPass"] = cfg_.staPass;
    doc["apSsid"] = cfg_.apSsid;
    doc["apPass"] = cfg_.apPass;
    serializeJson(doc, f);
    f.close();
    return true;
  }

  bool requireSetupAuth() {
    String provided = server_.header("X-Setup-Key");
    if (!constantTimeEquals(provided.c_str(), cfg_.apPass)) {
      server_.send(401, "application/json",
                   "{\"ok\":false,\"error\":\"UNAUTHORIZED\",\"message\":\"Invalid hotspot password (Setup Key).\"}");
      return false;
    }
    // Extend on-demand hotspot timeout on every authenticated config call.
    if (!AP_ALWAYS_ON) {
      apDisableAt_ = millis() + AP_ONDEMAND_TIMEOUT_MS;
      staLostApReason_ = false;
    }
    return true;
  }

  void handleResetButton(
      uint32_t now,
      uint8_t pin,
      bool& isDown,
      bool& waitRelease,
      uint32_t& pressedAt,
      uint8_t& stage,
      const char* label) {
    bool rawLow = (digitalRead(pin) == LOW);
    if (waitRelease) {
      if (!rawLow) waitRelease = false;
      return;
    }

    if (rawLow && !isDown) {
      isDown = true;
      pressedAt = now;
      stage = 0;
      return;
    }

    if (rawLow && isDown) {
      uint32_t heldMs = now - pressedAt;
      if (heldMs >= FULL_WIFI_RESET_HOLD_MS && stage < 3) {
        stage = 3;
        Serial.printf("[BTN] %s held 10s (release for full Wi-Fi reset)\n", label);
        if (blinkLedFn_) blinkLedFn_(4, 80);
      } else if (heldMs >= AP_RESET_HOLD_MS && stage < 2) {
        stage = 2;
        Serial.printf("[BTN] %s held 5s (release for Hotspot reset)\n", label);
        if (blinkLedFn_) blinkLedFn_(2, 100);
      } else if (heldMs >= AP_ENABLE_HOLD_MS && stage < 1) {
        stage = 1;
        Serial.printf("[BTN] %s held 2s (release to enable Hotspot)\n", label);
        if (blinkLedFn_) blinkLedFn_(1, 140);
      }
      return;
    }

    if (!rawLow && isDown) {
      uint8_t releasedStage = stage;
      isDown = false;
      stage = 0;
      if (releasedStage == 3) {
        Serial.printf("[BTN] %s -> FULL Wi-Fi + Hotspot reset!\n", label);
        resetAllNetworkCredentials(now);
        if (blinkLedFn_) blinkLedFn_(8, 60);
      } else if (releasedStage == 2) {
        Serial.printf("[BTN] %s -> Hotspot SSID/password reset to defaults!\n", label);
        resetApCredentials(now, true);
        if (blinkLedFn_) blinkLedFn_(5, 75);
      } else if (releasedStage == 1) {
        Serial.printf("[BTN] %s -> Enabling Hotspot (10 min)\n", label);
        enableAp(now, true);
        if (blinkLedFn_) blinkLedFn_(2, 90);
      }
    }
  }

  void registerRoutes() {
    server_.collectHeaders("X-Setup-Key");

    // Tiny unauthenticated ping so the Android app can verify phone is on the NodeMCU hotspot.
    server_.on("/api/ping", HTTP_GET, [this]() {
      JsonDocument doc;
      doc["ok"] = true;
      doc["deviceId"] = DEVICE_ID;
      doc["apSsid"] = cfg_.apSsid;
      doc["apRemainingSec"] = apRemainingSec(millis());
      doc["requiresKey"] = true;
      String out;
      serializeJson(doc, out);
      server_.send(200, "application/json", out);
    });

    server_.on("/api/status", HTTP_GET, [this]() {
      if (!requireSetupAuth()) return;
      bool staUp = (WiFi.status() == WL_CONNECTED);
      JsonDocument doc;
      doc["ok"] = true;
      doc["deviceId"] = DEVICE_ID;
      doc["staConnected"] = staUp;
      doc["staSsid"] = cfg_.staSsid;
      doc["staIp"] = staUp ? WiFi.localIP().toString() : "";
      doc["rssi"] = staUp ? WiFi.RSSI() : 0;
      doc["mqttConnected"] = isMqttConnectedFn_ ? isMqttConnectedFn_() : false;
      doc["apSsid"] = cfg_.apSsid;
      doc["apAlwaysOn"] = AP_ALWAYS_ON;
      doc["apRemainingSec"] = apRemainingSec(millis());
      doc["freeHeap"] = ESP.getFreeHeap();
      doc["ldrRaw"] = getLdrRawFn_ ? getLdrRawFn_() : -1;
      doc["ldrOnThreshold"] = getLdrOnFn_ ? getLdrOnFn_() : LDR_ON_THRESHOLD;
      doc["ldrOffThreshold"] = getLdrOffFn_ ? getLdrOffFn_() : LDR_OFF_THRESHOLD;
      String out;
      serializeJson(doc, out);
      server_.send(200, "application/json", out);
    });

    server_.on("/api/scan", HTTP_GET, [this]() {
      if (!requireSetupAuth()) return;
      int n = WiFi.scanComplete();
      if (n == WIFI_SCAN_FAILED) {
        WiFi.scanNetworksAsync([](int) {}, false);
        server_.send(202, "application/json", "{\"ok\":true,\"scanning\":true,\"networks\":[]}");
        return;
      }
      if (n == WIFI_SCAN_RUNNING) {
        server_.send(202, "application/json", "{\"ok\":true,\"scanning\":true,\"networks\":[]}");
        return;
      }

      JsonDocument doc;
      doc["ok"] = true;
      doc["scanning"] = false;
      JsonArray arr = doc["networks"].to<JsonArray>();
      int limit = n > 12 ? 12 : n;
      for (int i = 0; i < limit; ++i) {
        JsonObject item = arr.add<JsonObject>();
        item["ssid"] = WiFi.SSID(i);
        item["rssi"] = WiFi.RSSI(i);
        item["secure"] = (WiFi.encryptionType(i) != ENC_TYPE_NONE);
      }
      WiFi.scanDelete();
      String out;
      serializeJson(doc, out);
      server_.send(200, "application/json", out);
    });

    server_.on("/api/wifi", HTTP_POST, [this]() {
      if (!requireSetupAuth()) return;
      JsonDocument doc;
      DeserializationError err = deserializeJson(doc, server_.arg("plain"));
      if (err || !doc.is<JsonObject>()) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Invalid JSON body.\"}");
        return;
      }

      const char* ssid = doc["ssid"] | "";
      const char* pass = doc["password"] | "";
      size_t ssidLen = strlen(ssid);
      size_t passLen = strlen(pass);
      if (ssidLen < 1 || ssidLen > 32) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"SSID must be 1-32 characters.\"}");
        return;
      }
      if (passLen > 64 || (passLen > 0 && passLen < 8)) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Password must be empty (open) or 8-64 characters.\"}");
        return;
      }

      copyStr(cfg_.staSsid, sizeof(cfg_.staSsid), ssid);
      copyStr(cfg_.staPass, sizeof(cfg_.staPass), pass);
      saveConfig();
      pendingStaReconnectAt_ = millis() + 450UL;
      Serial.printf("[CFG] Updated router Wi-Fi SSID=\"%s\" (len=%u)\n", cfg_.staSsid, static_cast<unsigned>(ssidLen));
      server_.send(200, "application/json",
                   "{\"ok\":true,\"message\":\"Router Wi-Fi saved. Connecting now...\"}");
    });

    server_.on("/api/ap", HTTP_POST, [this]() {
      if (!requireSetupAuth()) return;
      JsonDocument doc;
      DeserializationError err = deserializeJson(doc, server_.arg("plain"));
      if (err || !doc.is<JsonObject>()) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Invalid JSON body.\"}");
        return;
      }

      const char* ssid = doc["ssid"] | "";
      const char* pass = doc["password"] | "";
      size_t ssidLen = strlen(ssid);
      size_t passLen = strlen(pass);
      if (ssidLen < 1 || ssidLen > 32) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Hotspot SSID must be 1-32 characters.\"}");
        return;
      }
      if (passLen < 8 || passLen > 63) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Hotspot password must be 8-63 characters (WPA2).\"}");
        return;
      }

      copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), ssid);
      copyStr(cfg_.apPass, sizeof(cfg_.apPass), pass);
      saveConfig();
      pendingApRestartAt_ = millis() + 700UL;
      pendingApEnable_ = true;
      Serial.printf("[CFG] Updated Hotspot SSID=\"%s\"\n", cfg_.apSsid);
      server_.send(200, "application/json",
                   "{\"ok\":true,\"message\":\"Hotspot updated. Reconnect phone using the new SSID and password.\"}");
    });

    server_.on("/api/ap/reset", HTTP_POST, [this]() {
      if (!requireSetupAuth()) return;
      copyStr(cfg_.apSsid, sizeof(cfg_.apSsid), AP_DEFAULT_SSID);
      copyStr(cfg_.apPass, sizeof(cfg_.apPass), AP_DEFAULT_PASSWORD);
      saveConfig();
      pendingApRestartAt_ = millis() + 700UL;
      pendingApEnable_ = true;
      Serial.printf("[CFG] Hotspot reset to default SSID=\"%s\"\n", cfg_.apSsid);
      JsonDocument resp;
      resp["ok"] = true;
      resp["apSsid"] = cfg_.apSsid;
      resp["message"] = "Hotspot reset to factory default. Reconnect phone using default credentials.";
      String out;
      serializeJson(resp, out);
      server_.send(200, "application/json", out);
    });

    server_.on("/api/ap/off", HTTP_POST, [this]() {
      if (!requireSetupAuth()) return;
      if (AP_ALWAYS_ON) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Hotspot is configured as always-on.\"}");
        return;
      }
      pendingApRestartAt_ = millis() + 500UL;
      pendingApEnable_ = false;
      server_.send(200, "application/json", "{\"ok\":true,\"message\":\"Turning hotspot off...\"}");
    });

    server_.on("/api/ldr", HTTP_POST, [this]() {
      if (!requireSetupAuth()) return;
      JsonDocument doc;
      DeserializationError err = deserializeJson(doc, server_.arg("plain"));
      if (err || !doc.is<JsonObject>()) {
        server_.send(400, "application/json", "{\"ok\":false,\"message\":\"Invalid JSON body.\"}");
        return;
      }

      if (doc["reset"].is<bool>() && doc["reset"].as<bool>()) {
        if (resetLdrFn_) resetLdrFn_();
        JsonDocument resp;
        resp["ok"] = true;
        resp["ldrOnThreshold"] = getLdrOnFn_ ? getLdrOnFn_() : LDR_ON_THRESHOLD;
        resp["ldrOffThreshold"] = getLdrOffFn_ ? getLdrOffFn_() : LDR_OFF_THRESHOLD;
        resp["message"] = "Light sensor thresholds reset to default.";
        String out;
        serializeJson(resp, out);
        server_.send(200, "application/json", out);
        return;
      }

      if (!doc["onThreshold"].is<int>() || !doc["offThreshold"].is<int>()) {
        server_.send(400, "application/json",
                     "{\"ok\":false,\"message\":\"onThreshold and offThreshold integers are required.\"}");
        return;
      }

      int onVal = doc["onThreshold"].as<int>();
      int offVal = doc["offThreshold"].as<int>();
      if (offVal < 0 || onVal > 1023 || offVal >= onVal) {
        server_.send(400, "application/json",
                     "{\"ok\":false,\"message\":\"Invalid range: require 0 <= OFF < ON <= 1023.\"}");
        return;
      }

      if (!setLdrFn_ || !setLdrFn_(onVal, offVal)) {
        server_.send(500, "application/json",
                     "{\"ok\":false,\"message\":\"Failed to save thresholds to EEPROM.\"}");
        return;
      }

      JsonDocument resp;
      resp["ok"] = true;
      resp["ldrOnThreshold"] = onVal;
      resp["ldrOffThreshold"] = offVal;
      resp["message"] = "Light sensor thresholds saved to Controller EEPROM.";
      String out;
      serializeJson(resp, out);
      server_.send(200, "application/json", out);
    });

    server_.onNotFound([this]() {
      server_.send(404, "application/json", "{\"ok\":false,\"message\":\"Endpoint not found.\"}");
    });
  }

  NetConfig cfg_{};
  ESP8266WebServer server_{CONFIG_HTTP_PORT};
  bool fsReady_ = false;
  bool apActive_ = false;
  bool staLostApReason_ = false;
  uint32_t apDisableAt_ = 0;
  uint32_t staLostSince_ = 0;
  uint32_t pendingApRestartAt_ = 0;
  bool pendingApEnable_ = false;
  uint32_t pendingStaReconnectAt_ = 0;

  bool flashDown_ = false;
  bool flashWaitRelease_ = false;
  uint32_t flashPressedAt_ = 0;
  uint8_t flashStage_ = 0;

  bool extDown_ = false;
  bool extWaitRelease_ = false;
  uint32_t extPressedAt_ = 0;
  uint8_t extStage_ = 0;

  bool (*isMqttConnectedFn_)() = nullptr;
  void (*onStaConfigChangedFn_)() = nullptr;
  void (*onStateDirtyFn_)() = nullptr;
  void (*blinkLedFn_)(uint8_t count, uint16_t ms) = nullptr;
  int (*getLdrRawFn_)() = nullptr;
  int (*getLdrOnFn_)() = nullptr;
  int (*getLdrOffFn_)() = nullptr;
  bool (*setLdrFn_)(int onVal, int offVal) = nullptr;
  void (*resetLdrFn_)() = nullptr;
};
